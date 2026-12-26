#include <libusb.h>
#include <ctype.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <unistd.h>
#include <limits.h>
#include <errno.h>
#include <poll.h>
#include <mbedtls/ctr_drbg.h>
#include <mbedtls/entropy.h>
#include <mbedtls/pk.h>
#include <mbedtls/ssl.h>
#include <mbedtls/x509_crt.h>
#include <mbedtls/error.h>
#include <mbedtls/version.h>
#if defined(MBEDTLS_DEBUG_C)
#include <mbedtls/debug.h>
#endif

#define APPLE_VID 0x05ac
#define MUX_CLASS 0xff
#define MUX_SUBCLASS 0xfe
#define MUX_PROTOCOL 0x02
#define RX_CAPACITY 4096
#define LOCKDOWN_STREAM_CAPACITY (128U * 1024U)
/* Keep each outbound USBMux TCP frame below 512 bytes total:
 * 36 bytes of MUX/TCP headers plus at most 448 TLS payload bytes. */
#define LOCKDOWN_TLS_MAX_SEGMENT_PAYLOAD 432U

struct rx_state {
    int done;
    enum libusb_transfer_status status;
    int actual_length;
};

static void LIBUSB_CALL rx_complete(struct libusb_transfer *transfer) {
    struct rx_state *state = (struct rx_state *)transfer->user_data;
    state->status = transfer->status;
    state->actual_length = transfer->actual_length;
    state->done = 1;
}

static void print_libusb_error(const char *where, int code) {
    fprintf(stderr, "%s: %s (%d)\n", where, libusb_error_name(code), code);
}

static void cancel_rx_and_wait(libusb_context *context,
                               struct libusb_transfer *transfer,
                               struct rx_state *state) {
    if (!transfer || state->done) return;
    libusb_cancel_transfer(transfer);
    for (int attempt = 0; attempt < 30 && !state->done; ++attempt) {
        struct timeval timeout = {0, 100000};
        int rc = libusb_handle_events_timeout_completed(context, &timeout, &state->done);
        if (rc != 0 && rc != LIBUSB_ERROR_INTERRUPTED) break;
    }
}

static int find_mux_target(libusb_device *device,
                           int *configuration_value,
                           int *interface_number,
                           uint8_t *endpoint_in,
                           uint8_t *endpoint_out) {
    struct libusb_device_descriptor descriptor;
    int rc = libusb_get_device_descriptor(device, &descriptor);
    if (rc != 0) return rc;

    for (int ci = descriptor.bNumConfigurations - 1; ci >= 0; --ci) {
        struct libusb_config_descriptor *config = NULL;
        rc = libusb_get_config_descriptor(device, (uint8_t)ci, &config);
        if (rc != 0 || !config) continue;

        int found = 0;
        for (int i = 0; i < config->bNumInterfaces && !found; ++i) {
            const struct libusb_interface *interface = &config->interface[i];
            for (int a = 0; a < interface->num_altsetting; ++a) {
                const struct libusb_interface_descriptor *alt = &interface->altsetting[a];
                if (alt->bInterfaceClass != MUX_CLASS ||
                    alt->bInterfaceSubClass != MUX_SUBCLASS ||
                    alt->bInterfaceProtocol != MUX_PROTOCOL ||
                    alt->bNumEndpoints != 2) continue;

                uint8_t in = 0, out = 0;
                for (int e = 0; e < alt->bNumEndpoints; ++e) {
                    const struct libusb_endpoint_descriptor *ep = &alt->endpoint[e];
                    if ((ep->bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) continue;
                    if ((ep->bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN) in = ep->bEndpointAddress;
                    else out = ep->bEndpointAddress;
                }
                if (in && out) {
                    *configuration_value = config->bConfigurationValue;
                    *interface_number = alt->bInterfaceNumber;
                    *endpoint_in = in;
                    *endpoint_out = out;
                    found = 1;
                    break;
                }
            }
        }
        libusb_free_config_descriptor(config);
        if (found) return 0;
    }
    return LIBUSB_ERROR_NOT_FOUND;
}

static void detach_configuration_interfaces(libusb_device_handle *handle,
                                             libusb_device *device,
                                             int configuration_value,
                                             const char *phase) {
    if (configuration_value <= 0) return;
    struct libusb_config_descriptor *config = NULL;
    int rc = libusb_get_config_descriptor_by_value(
        device, (uint8_t)configuration_value, &config
    );
    if (rc != 0 || !config) {
        fprintf(stdout, "USB_DRIVER_SCAN phase=%s config=%d error=%d\n",
                phase, configuration_value, rc);
        return;
    }

    for (int i = 0; i < config->bNumInterfaces; ++i) {
        const struct libusb_interface *interface = &config->interface[i];
        for (int a = 0; a < interface->num_altsetting; ++a) {
            int number = interface->altsetting[a].bInterfaceNumber;
            int active = libusb_kernel_driver_active(handle, (uint8_t)number);
            int detach = libusb_detach_kernel_driver(handle, (uint8_t)number);
            fprintf(stdout,
                    "USB_DRIVER_DETACH phase=%s interface=%d active=%d detach=%d\n",
                    phase, number, active, detach);
            // NOT_FOUND means no kernel driver was attached. NOT_SUPPORTED
            // means this Android kernel does not expose the driver query;
            // continue and let SET_CONFIGURATION provide the definitive result.
        }
    }
    libusb_free_config_descriptor(config);
}

static int send_packet(libusb_device_handle *handle, uint8_t endpoint,
                       const unsigned char *data, int length) {
    int transferred = 0;
    int rc = libusb_bulk_transfer(handle, endpoint, (unsigned char *)data,
                                  length, &transferred, 7000);
    if (rc != 0) return rc;
    if (transferred != length) return LIBUSB_ERROR_IO;
    return 0;
}


static void put_be16(unsigned char *p, uint16_t v) {
    p[0] = (unsigned char)(v >> 8);
    p[1] = (unsigned char)v;
}
static void put_be32(unsigned char *p, uint32_t v) {
    p[0] = (unsigned char)(v >> 24);
    p[1] = (unsigned char)(v >> 16);
    p[2] = (unsigned char)(v >> 8);
    p[3] = (unsigned char)v;
}
static uint16_t get_be16(const unsigned char *p) {
    return (uint16_t)(((uint16_t)p[0] << 8) | p[1]);
}
static uint32_t get_be32(const unsigned char *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}
static int mux_seq_after(uint16_t a, uint16_t b) {
    return (int16_t)(a - b) > 0;
}

/* USBMux v2 rx_seq acknowledges the peer's tx_seq stream. It is not an
 * echo of the peer's rx_seq (which merely reflects our previous value).
 * The protocol uses the next expected 16-bit sequence number. */
static void update_peer_mux_rx_ack(uint16_t *peer_mux_rx_ack,
                                   uint16_t device_tx_seq) {
    if (!peer_mux_rx_ack) return;
    uint16_t next_expected = (uint16_t)(device_tx_seq + 1U);
    if (mux_seq_after(next_expected, *peer_mux_rx_ack)) {
        *peer_mux_rx_ack = next_expected;
    }
}
static int send_mux_tcp(libusb_device_handle *handle, uint8_t endpoint_out,
                        uint16_t mux_tx, uint16_t mux_rx,
                        uint16_t source_port, uint16_t destination_port,
                        uint32_t tcp_seq, uint32_t tcp_ack, uint8_t flags) {
    unsigned char packet[36];
    memset(packet, 0, sizeof(packet));
    put_be32(packet, 6);
    put_be32(packet + 4, sizeof(packet));
    put_be32(packet + 8, 0xfeedface);
    put_be16(packet + 12, mux_tx);
    put_be16(packet + 14, mux_rx);
    put_be16(packet + 16, source_port);
    put_be16(packet + 18, destination_port);
    put_be32(packet + 20, tcp_seq);
    put_be32(packet + 24, tcp_ack);
    packet[28] = 0x50;
    packet[29] = flags;
    put_be16(packet + 30, 0x0200);
    fprintf(stdout,
            "USBMUX_V2_TX host_tx_seq=%u host_rx_seq=%u tcp_seq=%u tcp_ack=%u flags=0x%02x\n",
            mux_tx, mux_rx, tcp_seq, tcp_ack, flags);
    return send_packet(handle, endpoint_out, packet, sizeof(packet));
}
/* Read one complete usbmux v2 TCP frame. The device may emit a short
 * 20-byte MUX control frame after SETUP; it is not a TCP SYN/ACK and must
 * not be mistaken for a truncated TCP packet. Skip non-TCP mux frames. */
static int read_mux_tcp_packet(libusb_device_handle *handle, uint8_t endpoint_in,
                               unsigned char *buffer, int capacity,
                               int *transferred, uint16_t *peer_mux_rx_ack,
                               const char *where, unsigned int timeout_ms,
                               int max_attempts) {
    if (max_attempts <= 0) return LIBUSB_ERROR_INVALID_PARAM;
    for (int attempt = 0; attempt < max_attempts; ++attempt) {
        int got = 0;
        int rc = libusb_bulk_transfer(handle, endpoint_in, buffer, capacity,
                                      &got, timeout_ms);
        if (rc != 0) {
            print_libusb_error(where, rc);
            return rc;
        }
        if (got < 16) {
            fprintf(stderr, "LOCKDOWN_MUX_SHORT_HEADER bytes=%d prefix=", got);
            for (int i = 0; i < got; ++i) fprintf(stderr, "%02x", buffer[i]);
            fprintf(stderr, "\n");
            continue;
        }

        uint32_t protocol = get_be32(buffer);
        uint32_t declared = get_be32(buffer + 4);
        uint32_t magic = get_be32(buffer + 8);

        // Some iOS USBMux implementations emit a 20-byte protocol-0 control
        // record here. Its third word is the control value (2), not the v2
        // TCP magic (0xfeedface). Recognize only the exact observed shape.
        if (protocol == 0 && declared == 20 && got == 20 && magic == 2) {
            fprintf(stdout, "USBMUX_CONTROL_V0 type=%u declared=%u bytes=%d hex=",
                    magic, declared, got);
            for (int i = 0; i < got; ++i) fprintf(stdout, "%02x", buffer[i]);
            fprintf(stdout, "\n");
            fflush(stdout);
            continue;
        }

        /* The host-to-device USBMux v2 TCP magic is 0xfeedface,
         * while observed device-to-host TCP frames use 0xfaceface.
         * Validate direction-specific magic on receive; rejecting the
         * device's 0xfaceface frame prevents Lockdown TCP from starting. */
        if (declared < 16 || declared > (uint32_t)capacity ||
            (magic != 0xfaceface && magic != 0xfeedface)) {
            fprintf(stderr,
                    "LOCKDOWN_MUX_BAD_HEADER protocol=%u magic=0x%08x declared=%u received=%d hex=",
                    protocol, magic, declared, got);
            for (int i = 0; i < got; ++i) fprintf(stderr, "%02x", buffer[i]);
            fprintf(stderr, "\n");
            return LIBUSB_ERROR_IO;
        }

        while ((uint32_t)got < declared) {
            int more = 0;
            rc = libusb_bulk_transfer(handle, endpoint_in, buffer + got,
                                      (int)declared - got, &more, timeout_ms);
            if (rc != 0 || more <= 0) {
                fprintf(stderr, "LOCKDOWN_TCP_FRAME_INCOMPLETE declared=%u received=%d\n", declared, got);
                return rc != 0 ? rc : LIBUSB_ERROR_IO;
            }
            got += more;
        }
        if ((uint32_t)got != declared) {
            fprintf(stderr, "LOCKDOWN_TCP_FRAME_LENGTH_MISMATCH declared=%u received=%d\n", declared, got);
            return LIBUSB_ERROR_IO;
        }

        uint16_t device_tx_seq = get_be16(buffer + 12);
        uint16_t device_rx_seq = get_be16(buffer + 14);
        if (peer_mux_rx_ack) {
            update_peer_mux_rx_ack(peer_mux_rx_ack, device_tx_seq);
            fprintf(stdout,
                    "USBMUX_V2_RX protocol=%u device_tx_seq=%u device_rx_seq=%u host_rx_seq=%u\n",
                    protocol, device_tx_seq, device_rx_seq, *peer_mux_rx_ack);
        }

        if (protocol != 6) {
            if (protocol == 1 && declared > 16) {
                unsigned int control_type = buffer[16];
                fprintf(stdout, "USBMUX_CONTROL type=%u device_tx_seq=%u device_rx_seq=%u bytes=%u text=",
                        control_type, get_be16(buffer + 12), get_be16(buffer + 14),
                        declared - 17);
                for (uint32_t i = 17; i < declared; ++i) {
                    unsigned char ch = buffer[i];
                    fputc((ch >= 32 && ch <= 126) ? ch : '.', stdout);
                }
                fprintf(stdout, "\n");
            } else {
                fprintf(stdout, "LOCKDOWN_MUX_SKIP protocol=%u declared=%u bytes=%d\n",
                        protocol, declared, got);
            }
            fflush(stdout);
            continue;
        }

        if (declared < 36) {
            fprintf(stderr, "LOCKDOWN_TCP_HEADER_TOO_SHORT declared=%u\n", declared);
            return LIBUSB_ERROR_IO;
        }
        *transferred = got;
        return 0;
    }
    fprintf(stderr, "LOCKDOWN_MUX_NO_TCP_FRAME after=%d packets\n", max_attempts);
    return LIBUSB_ERROR_TIMEOUT;
}

/* Last peer flow-control values observed on the current Lockdown TCP stream.
 * USBMux fake-TCP represents the advertised window in 256-byte units. */
static uint32_t lockdown_last_peer_tcp_ack = 0;
static uint32_t lockdown_last_peer_tcp_window = 0;
static uint16_t lockdown_last_peer_tcp_window_raw = 0;
static int lockdown_last_peer_tcp_flow_valid = 0;

/* Request a small set of unpaired Lockdown values. This is a capability probe,
 * not a substitute for pairing: iOS may reject individual keys until paired. */
static int lockdown_get_value(libusb_device_handle *handle,
                              uint8_t endpoint_in, uint8_t endpoint_out,
                              uint16_t *peer_mux_rx_ack, uint16_t source_port,
                              uint16_t lockdown_port, uint32_t *send_seq,
                              uint32_t *recv_next, uint16_t *next_packet_id,
                              const char *key) {
    if (!next_packet_id) return LIBUSB_ERROR_INVALID_PARAM;
    char plist[512];
    snprintf(plist, sizeof(plist),
             "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
             "<plist version=\"1.0\"><dict>"
             "<key>Label</key><string>DroidTools</string>"
             "<key>Request</key><string>GetValue</string>"
             "<key>Key</key><string>%s</string>"
             "</dict></plist>", key);
    uint32_t plist_length = (uint32_t)strlen(plist);
    unsigned char payload[520];
    put_be32(payload, plist_length);
    memcpy(payload + 4, plist, plist_length);
    uint32_t payload_length = plist_length + 4;
    uint32_t mux_length = 36 + payload_length;
    unsigned char packet[600];
    memset(packet, 0, mux_length);
    put_be32(packet, 6);
    put_be32(packet + 4, mux_length);
    put_be32(packet + 8, 0xfeedface);
    put_be16(packet + 12, *next_packet_id);
    put_be16(packet + 14, *peer_mux_rx_ack);
    put_be16(packet + 16, source_port);
    put_be16(packet + 18, lockdown_port);
    put_be32(packet + 20, *send_seq);
    put_be32(packet + 24, *recv_next);
    packet[28] = 0x50;
    packet[29] = 0x10;
    put_be16(packet + 30, 0x0200);
    memcpy(packet + 36, payload, payload_length);
    int rc = send_packet(handle, endpoint_out, packet, (int)mux_length);
    if (rc != 0) {
        print_libusb_error("send Lockdown GetValue", rc);
        return rc;
    }
    (*next_packet_id)++;
    *send_seq += payload_length;

    unsigned char stream[8192];
    size_t stream_length = 0;
    uint32_t expected_length = 0;
    unsigned char response[4096];
    for (int attempt = 0; attempt < 8; ++attempt) {
        int transferred = 0;
        rc = read_mux_tcp_packet(handle, endpoint_in, response,
                                  (int)sizeof(response), &transferred, peer_mux_rx_ack,
                                  "read Lockdown GetValue response", 2000U, 16);
        if (rc != 0) return rc;
        if (transferred < 36 || get_be32(response) != 6 ||
            get_be32(response + 8) != 0xfaceface) return LIBUSB_ERROR_IO;
        uint32_t packet_length = get_be32(response + 4);
        uint8_t tcp_header_length = (uint8_t)((response[28] >> 4) * 4);
        if (packet_length < (uint32_t)(16 + tcp_header_length) ||
            packet_length > (uint32_t)transferred || tcp_header_length < 20)
            return LIBUSB_ERROR_IO;
        uint32_t peer_seq = get_be32(response + 20);
        uint32_t peer_ack = get_be32(response + 24);
        lockdown_last_peer_tcp_window_raw = get_be16(response + 30);
        lockdown_last_peer_tcp_ack = peer_ack;
        lockdown_last_peer_tcp_window = (uint32_t)lockdown_last_peer_tcp_window_raw << 8;
        lockdown_last_peer_tcp_flow_valid = 1;
        fprintf(stdout,
                "LOCKDOWN_TCP_PEER_FLOW ack=%u send_seq=%u window_raw=%u window_bytes=%u\n",
                peer_ack, *send_seq, lockdown_last_peer_tcp_window_raw,
                lockdown_last_peer_tcp_window);
        uint8_t flags = response[29];
        size_t offset = 16 + tcp_header_length;
        size_t count = packet_length - offset;
        if (flags & 0x04) return LIBUSB_ERROR_PIPE;
        if (count > 0) {
            if (peer_seq != *recv_next || stream_length + count > sizeof(stream))
                return LIBUSB_ERROR_IO;
            memcpy(stream + stream_length, response + offset, count);
            stream_length += count;
            *recv_next += (uint32_t)count;
            rc = send_mux_tcp(handle, endpoint_out, *next_packet_id,
                              *peer_mux_rx_ack, source_port, lockdown_port,
                              *send_seq, *recv_next, 0x10);
            if (rc != 0) return rc;
            (*next_packet_id)++;
            if (stream_length >= 4 && expected_length == 0) {
                expected_length = get_be32(stream);
                if (expected_length == 0 || expected_length > sizeof(stream) - 5)
                    return LIBUSB_ERROR_IO;
            }
            if (expected_length > 0 &&
                stream_length >= (size_t)expected_length + 4) break;
        } else if (flags & 0x01) {
            return LIBUSB_ERROR_PIPE;
        }
    }
    if (expected_length == 0 ||
        stream_length < (size_t)expected_length + 4) return LIBUSB_ERROR_TIMEOUT;
    stream[4 + expected_length] = 0;
    const char *xml = (const char *)(stream + 4);
    const char *error_key = strstr(xml, "<key>Error</key>");
    const char *error_value = error_key ? strstr(error_key, "<string>") : NULL;
    if (error_value) {
        error_value += 8;
        const char *end = strstr(error_value, "</string>");
        if (end) fprintf(stdout, "LOCKDOWN_GETVALUE key=%s error=%.*s\n",
                         key, (int)(end - error_value), error_value);
        else fprintf(stdout, "LOCKDOWN_GETVALUE key=%s returned_error\n", key);
        return 1;
    }
    const char *value_key = strstr(xml, "<key>Value</key>");
    if (value_key) {
        const char *value_start = strstr(value_key, "<string>");
        const char *value_end = value_start ? strstr(value_start + 8, "</string>") : NULL;
        if (value_start && value_end) {
            value_start += 8;
            if (strcmp(key, "UniqueDeviceID") == 0) {
                int private_length = (int)(value_end - value_start);
                if (private_length > 128) private_length = 128;
                fprintf(stdout, "LOCKDOWN_GETVALUE key=UniqueDeviceID value=hidden\n");
                fprintf(stdout, "DROIDTOOLS_PRIVATE_UDID=%.*s\n",
                        private_length, value_start);
            } else {
                fprintf(stdout, "LOCKDOWN_GETVALUE key=%s value=%.*s\n",
                        key, (int)(value_end - value_start), value_start);
            }
            return 0;
        }
        value_start = strstr(value_key, "<integer>");
        value_end = value_start ? strstr(value_start + 9, "</integer>") : NULL;
        if (value_start && value_end) {
            value_start += 9;
            fprintf(stdout, "LOCKDOWN_GETVALUE key=%s value=%.*s\n",
                    key, (int)(value_end - value_start), value_start);
            return 0;
        }
        if (strstr(value_key, "<true/>") || strstr(value_key, "<true />")) {
            fprintf(stdout, "LOCKDOWN_GETVALUE key=%s value=true\n", key);
            return 0;
        }
        if (strstr(value_key, "<false/>") || strstr(value_key, "<false />")) {
            fprintf(stdout, "LOCKDOWN_GETVALUE key=%s value=false\n", key);
            return 0;
        }
    }
    fprintf(stdout, "LOCKDOWN_GETVALUE key=%s returned_non_string_or_unavailable\n", key);
    return 1;
}


/* Probe important individual keys even when GetValue without a Key succeeds.
 * The full dictionary can omit optional/protected values while individual
 * requests still return them on some iOS releases. */
static int lockdown_probe_known_values(libusb_device_handle *handle,
                                       uint8_t endpoint_in, uint8_t endpoint_out,
                                       uint16_t *peer_mux_rx_ack, uint16_t source_port,
                                       uint16_t lockdown_port, uint32_t *send_seq,
                                       uint32_t *recv_next, uint16_t first_packet_id) {
    static const char *keys[] = {
        "SerialNumber", "InternationalMobileEquipmentIdentity",
        "InternationalMobileEquipmentIdentity2", "MobileEquipmentIdentifier", "MEID",
        "DeviceColor", "DeviceRGBColor", "DeviceColorMapPolicy",
        "DeviceEnclosureColor", "DeviceEnclosureRGBColor", "DeviceBackingColor",
        "DeviceBackGlassMaterial", "DeviceCoverGlassColor", "DeviceCoverGlassMaterial",
        "DeviceHousingColor", "DeviceHousingColorUncooked", "DeviceStingHousingColor",
        "DeviceEnclosureMaterial", "BatteryCurrentCapacity", "CurrentCapacity",
        "BatteryIsCharging", "IsCharging", "BatteryHealth", "CycleCount",
        "BatteryCycleCount", "MaximumCapacityPercent", "MaximumCapacity",
        "DesignCapacity", "NominalChargeCapacity", "BatteryDesignCapacity",
        "AppleRawMaxCapacity", "AppleRawCurrentCapacity", "BatteryHealthMetric",
        "BasebandVersion", "BasebandSerialNumber", "WiFiAddress",
        "BluetoothAddress", "EthernetAddress", "TelephonyCapability",
        "ActivationState", "FMMEnabled", "PasswordProtected",
        "TotalDataCapacity", "TotalDataAvailable", "UniqueDeviceID"
    };
    int successes = 0;
    uint16_t packet_id = first_packet_id;
    for (size_t i = 0; i < sizeof(keys) / sizeof(keys[0]); ++i) {
        int rc = lockdown_get_value(handle, endpoint_in, endpoint_out,
                                    peer_mux_rx_ack, source_port, lockdown_port,
                                    send_seq, recv_next, &packet_id, keys[i]);
        if (rc == 0) successes++;
    }
    fprintf(stdout, "LOCKDOWN_KNOWN_VALUE_PROBE_RESULT success=%d total=%zu\n",
            successes, sizeof(keys) / sizeof(keys[0]));
    return packet_id;
}

/* Send an arbitrary length-prefixed Lockdown plist and collect one response. */
static int lockdown_exchange_xml(libusb_device_handle *handle,
                                 uint8_t endpoint_in, uint8_t endpoint_out,
                                 uint16_t *peer_mux_rx_ack, uint16_t source_port,
                                 uint16_t lockdown_port, uint32_t *send_seq,
                                 uint32_t *recv_next, uint16_t *next_packet_id,
                                 const char *plist_xml,
                                 char *out, size_t out_capacity) {
    if (!next_packet_id || !plist_xml || !out || out_capacity < 2)
        return LIBUSB_ERROR_INVALID_PARAM;
    size_t plist_length = strlen(plist_xml);
    if (plist_length == 0 || plist_length > 32768) return LIBUSB_ERROR_INVALID_PARAM;
    uint32_t payload_length = (uint32_t)plist_length + 4;
    uint32_t mux_length = 36 + payload_length;
    unsigned char *packet = (unsigned char *)calloc(1, mux_length);
    if (!packet) return LIBUSB_ERROR_NO_MEM;

    put_be32(packet, 6);
    put_be32(packet + 4, mux_length);
    put_be32(packet + 8, 0xfeedface);
    put_be16(packet + 12, *next_packet_id);
    put_be16(packet + 14, *peer_mux_rx_ack);
    put_be16(packet + 16, source_port);
    put_be16(packet + 18, lockdown_port);
    put_be32(packet + 20, *send_seq);
    put_be32(packet + 24, *recv_next);
    packet[28] = 0x50;
    packet[29] = 0x10;
    put_be16(packet + 30, 0x0200);
    put_be32(packet + 36, (uint32_t)plist_length);
    memcpy(packet + 40, plist_xml, plist_length);

    int rc = send_packet(handle, endpoint_out, packet, (int)mux_length);
    free(packet);
    if (rc != 0) return rc;
    (*next_packet_id)++;
    *send_seq += payload_length;

    unsigned char stream[LOCKDOWN_STREAM_CAPACITY];
    unsigned char response[RX_CAPACITY];
    size_t stream_length = 0;
    uint32_t expected_length = 0;

    for (int attempt = 0; attempt < 48; ++attempt) {
        int transferred = 0;
        rc = read_mux_tcp_packet(handle, endpoint_in, response,
                                  (int)sizeof(response), &transferred, peer_mux_rx_ack,
                                  "read Lockdown plist response", 2000U, 16);
        if (rc != 0) return rc;
        if (transferred < 36 || get_be32(response) != 6 ||
            get_be32(response + 8) != 0xfaceface) return LIBUSB_ERROR_IO;

        uint32_t packet_length = get_be32(response + 4);
        uint8_t tcp_header_length = (uint8_t)((response[28] >> 4) * 4);
        if (tcp_header_length < 20 ||
            packet_length < (uint32_t)(16 + tcp_header_length) ||
            packet_length > (uint32_t)transferred) return LIBUSB_ERROR_IO;

        uint32_t peer_seq = get_be32(response + 20);
        uint32_t peer_ack = get_be32(response + 24);
        lockdown_last_peer_tcp_window_raw = get_be16(response + 30);
        lockdown_last_peer_tcp_ack = peer_ack;
        lockdown_last_peer_tcp_window = (uint32_t)lockdown_last_peer_tcp_window_raw << 8;
        lockdown_last_peer_tcp_flow_valid = 1;
        fprintf(stdout,
                "LOCKDOWN_TCP_PEER_FLOW ack=%u send_seq=%u window_raw=%u window_bytes=%u\n",
                peer_ack, *send_seq, lockdown_last_peer_tcp_window_raw,
                lockdown_last_peer_tcp_window);
        uint8_t flags = response[29];
        size_t payload_offset = 16 + tcp_header_length;
        size_t count = packet_length - payload_offset;

        if (flags & 0x04) {
            fprintf(stdout, "LOCKDOWN_PAIR_TCP_RESET\n");
            return LIBUSB_ERROR_PIPE;
        }
        if (count > 0) {
            if (peer_seq != *recv_next || stream_length + count > sizeof(stream))
                return LIBUSB_ERROR_IO;
            memcpy(stream + stream_length, response + payload_offset, count);
            stream_length += count;
            *recv_next += (uint32_t)count;

            rc = send_mux_tcp(handle, endpoint_out, *next_packet_id,
                              *peer_mux_rx_ack, source_port, lockdown_port,
                              *send_seq, *recv_next, 0x10);
            if (rc != 0) return rc;
            (*next_packet_id)++;

            if (stream_length >= 4 && expected_length == 0) {
                expected_length = get_be32(stream);
                if (expected_length == 0 || expected_length > sizeof(stream) - 4)
                    return LIBUSB_ERROR_IO;
            }
            if (expected_length > 0 &&
                stream_length >= (size_t)expected_length + 4) break;
        }
        if (flags & 0x01) {
            *recv_next += 1;
            send_mux_tcp(handle, endpoint_out, *next_packet_id,
                         *peer_mux_rx_ack, source_port, lockdown_port,
                         *send_seq, *recv_next, 0x10);
            (*next_packet_id)++;
            break;
        }
    }

    if (expected_length == 0 ||
        stream_length < (size_t)expected_length + 4) return LIBUSB_ERROR_TIMEOUT;
    if ((size_t)expected_length + 1 > out_capacity) return LIBUSB_ERROR_OVERFLOW;
    memcpy(out, stream + 4, expected_length);
    out[expected_length] = '\0';
    return 0;
}


/* Decode the small set of XML entities used in Lockdown string values. */
static void lockdown_xml_text(const char *source, size_t length,
                              char *target, size_t capacity) {
    size_t out = 0;
    for (size_t i = 0; i < length && out + 1 < capacity; ) {
        if (source[i] == '&') {
            const char *entity = source + i;
            size_t remaining = length - i;
            char decoded = 0;
            size_t consumed = 0;
            if (remaining >= 5 && !strncmp(entity, "&amp;", 5)) { decoded = '&'; consumed = 5; }
            else if (remaining >= 4 && !strncmp(entity, "&lt;", 4)) { decoded = '<'; consumed = 4; }
            else if (remaining >= 4 && !strncmp(entity, "&gt;", 4)) { decoded = '>'; consumed = 4; }
            else if (remaining >= 6 && !strncmp(entity, "&quot;", 6)) { decoded = '"'; consumed = 6; }
            else if (remaining >= 6 && !strncmp(entity, "&apos;", 6)) { decoded = '\''; consumed = 6; }
            if (consumed) {
                target[out++] = decoded;
                i += consumed;
                continue;
            }
        }
        unsigned char ch = (unsigned char)source[i++];
        if (ch == '\r' || ch == '\n' || ch == '\t') ch = ' ';
        if (ch >= 0x20) target[out++] = (char)ch;
    }
    target[out] = '\0';
}

/* Parse a plist boolean after a dictionary key. Return 1=true, 0=false, -1=missing/invalid. */
static int lockdown_xml_boolean_value(const char *xml, const char *key) {
    if (!xml || !key) return -1;
    char key_tag[256];
    int written = snprintf(key_tag, sizeof(key_tag), "<key>%s</key>", key);
    if (written <= 0 || (size_t)written >= sizeof(key_tag)) return -1;
    const char *entry = strstr(xml, key_tag);
    if (!entry) return -1;
    const char *value = entry + (size_t)written;
    while (*value == ' ' || *value == '\r' || *value == '\n' || *value == '\t') value++;
    if (!strncmp(value, "<true/>", 7) || !strncmp(value, "<true />", 8)) return 1;
    if (!strncmp(value, "<false/>", 8) || !strncmp(value, "<false />", 9)) return 0;
    return -1;
}

/* Read a simple XML plist string value such as HostID from a PairRecord. */
static int lockdown_xml_string_value(const char *xml, const char *key,
                                     char *out, size_t out_capacity) {
    if (!xml || !key || !out || out_capacity < 2) return -1;
    char key_tag[256];
    int written = snprintf(key_tag, sizeof(key_tag), "<key>%s</key>", key);
    if (written <= 0 || (size_t)written >= sizeof(key_tag)) return -1;
    const char *entry = strstr(xml, key_tag);
    if (!entry) return -1;
    const char *start = strstr(entry + (size_t)written, "<string>");
    if (!start) return -1;
    start += 8;
    const char *end = strstr(start, "</string>");
    if (!end || end < start) return -1;
    size_t length = (size_t)(end - start);
    if (length == 0 || length >= out_capacity) return -1;
    memcpy(out, start, length);
    out[length] = '\0';
    return 0;
}


static int lockdown_xml_integer_value(const char *xml, const char *key, int *out) {
    if (!xml || !key || !out) return -1;
    char key_tag[256];
    int written = snprintf(key_tag, sizeof(key_tag), "<key>%s</key>", key);
    if (written <= 0 || (size_t)written >= sizeof(key_tag)) return -1;
    const char *entry = strstr(xml, key_tag);
    if (!entry) return -1;
    const char *value = entry + (size_t)written;
    const char *integer = strstr(value, "<integer>");
    if (!integer) return -1;
    integer += strlen("<integer>");
    char *end = NULL;
    long parsed = strtol(integer, &end, 10);
    if (end == integer || !end || parsed < 1 || parsed > 65535) return -1;
    *out = (int)parsed;
    return 0;
}

/*
 * Establish an authenticated Lockdown session after pairing. Some iOS builds
 * permit a non-SSL session; others require TLS. Never continue with plaintext
 * requests when the device explicitly asks for SSL.
 */
static int lockdown_start_session(libusb_device_handle *handle,
                                  uint8_t endpoint_in, uint8_t endpoint_out,
                                  uint16_t *peer_mux_rx_ack, uint16_t source_port,
                                  uint16_t lockdown_port, uint32_t *send_seq,
                                  uint32_t *recv_next, uint16_t *next_packet_id,
                                  const char *pair_record_dict,
                                  int *ssl_enabled) {
    char host_id[160];
    char system_buid[160];
    if (lockdown_xml_string_value(pair_record_dict, "HostID",
                                  host_id, sizeof(host_id)) != 0 ||
        lockdown_xml_string_value(pair_record_dict, "SystemBUID",
                                  system_buid, sizeof(system_buid)) != 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_FAILED reason=PAIR_RECORD_HOST_FIELDS_MISSING\n");
        return -1;
    }

    char request[1024];
    int request_length = snprintf(
        request, sizeof(request),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>StartSession</string>"
        "<key>HostID</key><string>%s</string>"
        "<key>SystemBUID</key><string>%s</string>"
        "</dict></plist>",
        host_id, system_buid
    );
    if (request_length <= 0 || (size_t)request_length >= sizeof(request)) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_FAILED reason=REQUEST_TOO_LARGE\n");
        return -1;
    }

    char response[8192];
    int rc = lockdown_exchange_xml(
        handle, endpoint_in, endpoint_out, peer_mux_rx_ack, source_port,
        lockdown_port, send_seq, recv_next, next_packet_id,
        request, response, sizeof(response)
    );
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_TRANSPORT_ERROR rc=%d\n", rc);
        return rc;
    }

    char session_error[128] = "";
    if (lockdown_xml_string_value(response, "Error",
                                  session_error, sizeof(session_error)) == 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_REJECTED error=%s\n", session_error);
        /* A missing HostID is the one safe signal to begin Pair. Other errors
           must be surfaced instead of blindly showing another trust prompt. */
        if (strcmp(session_error, "InvalidHostID") == 0) return 2;
        return 1;
    }

    char session_id[256] = "";
    (void)lockdown_xml_string_value(response, "SessionID",
                                    session_id, sizeof(session_id));
    int requires_ssl = lockdown_xml_boolean_value(response, "EnableSessionSSL");
    if (ssl_enabled) *ssl_enabled = requires_ssl;

    if (!session_id[0]) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_FAILED reason=SESSION_ID_MISSING\n");
        return -1;
    }
    if (requires_ssl < 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_FAILED reason=ENABLE_SESSION_SSL_MISSING_OR_INVALID\n");
        return -1;
    }
    fprintf(stdout, "LOCKDOWN_START_SESSION_OK enable_ssl=%d session_id_present=1\n",
            requires_ssl);
    if (requires_ssl == 1) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_TLS_REQUIRED\n");
    } else {
        fprintf(stdout, "LOCKDOWN_START_SESSION_PLAINTEXT_ALLOWED\n");
    }
    return 0;
}


/*
 * Lockdown switches the existing usbmux TCP byte stream to TLS immediately
 * after a successful StartSession when EnableSessionSSL is true. The TLS
 * client identity is supplied by the Android PairRecord adapter as a PEM
 * certificate/private-key pair (RootCertificate + RootPrivateKey, matching libimobiledevice).
 * Credentials are supplied through a short-lived 0600 file and are never
 * printed to the diagnostic log.
 */
/* Implemented below the plist container helpers; used by the TLS request path. */
static int lockdown_log_value_dictionary(const char *xml, const char *prefix);

struct lockdown_tls_transport {
    libusb_device_handle *handle;
    uint8_t endpoint_in;
    uint8_t endpoint_out;
    uint16_t *peer_mux_rx_ack;
    uint16_t source_port;
    uint16_t lockdown_port;
    uint32_t *send_seq;
    uint32_t *recv_next;
    uint16_t next_mux_packet_id;
    unsigned char pending[RX_CAPACITY];
    size_t pending_length;
    size_t pending_offset;
    int nonblocking_reads;
    int peer_fin_received;
    int peer_fin_eof_reported;
    uint32_t last_peer_ack;
    uint32_t last_peer_window;
    int peer_ack_valid;
    int peer_window_valid;
    unsigned char unacked_segment[1200];
    uint32_t unacked_seq;
    size_t unacked_length;
    unsigned int unacked_retries;
    int socket_fd;
};

struct lockdown_tls_session {
    struct lockdown_tls_transport transport;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config config;
    mbedtls_entropy_context entropy;
    mbedtls_ctr_drbg_context ctr_drbg;
    mbedtls_x509_crt client_certificate;
    mbedtls_pk_context client_private_key;
};

/* Used only by the upstream iproxy TCP-mode handshake. */
static int lockdown_tls_socket_fd = -1;

static void lockdown_tls_log_record(const char *direction,
                                     const unsigned char *data, size_t length) {
    if (!direction || !data || length < 5) return;
    unsigned int type = data[0];
    if (type < 20 || type > 24) return;
    unsigned int version = ((unsigned int)data[1] << 8) | data[2];
    unsigned int record_length = ((unsigned int)data[3] << 8) | data[4];
    fprintf(stdout,
            "LOCKDOWN_TLS_RECORD direction=%s type=%u version=0x%04x record_bytes=%u available=%zu\n",
            direction, type, version, record_length, length);
    if (type == 21 && length >= 7) {
        fprintf(stdout, "LOCKDOWN_TLS_ALERT direction=%s level=%u description=%u\n",
                direction, data[5], data[6]);
    }
}

static int lockdown_tcp_seq_after(uint32_t a, uint32_t b) {
    return (int32_t)(a - b) > 0;
}

/* Apply a peer ACK/window update and trim the retained retransmission segment.
 * Only ACKs within the sent sequence range are accepted. */
static void lockdown_tls_update_peer_flow(
        struct lockdown_tls_transport *transport,
        uint32_t peer_ack, uint32_t peer_window) {
    if (!transport || !transport->send_seq ||
        lockdown_tcp_seq_after(peer_ack, *transport->send_seq))
        return;

    if (peer_ack == transport->last_peer_ack ||
        !transport->peer_ack_valid ||
        lockdown_tcp_seq_after(peer_ack, transport->last_peer_ack)) {
        transport->last_peer_ack = peer_ack;
        transport->peer_ack_valid = 1;
        transport->last_peer_window = peer_window;
        transport->peer_window_valid = 1;
    }

    if (transport->unacked_length > 0) {
        uint32_t acked = peer_ack - transport->unacked_seq;
        if (acked > 0 && acked < 0x80000000U) {
            if ((size_t)acked >= transport->unacked_length) {
                fprintf(stdout,
                        "LOCKDOWN_TLS_TCP_ACKED seq=%u bytes=%zu ack=%u\n",
                        transport->unacked_seq, transport->unacked_length,
                        peer_ack);
                transport->unacked_length = 0;
                transport->unacked_retries = 0;
            } else {
                size_t partial = (size_t)acked;
                memmove(transport->unacked_segment,
                        transport->unacked_segment + partial,
                        transport->unacked_length - partial);
                transport->unacked_seq = peer_ack;
                transport->unacked_length -= partial;
                fprintf(stdout,
                        "LOCKDOWN_TLS_TCP_PARTIAL_ACK seq=%u bytes=%zu remaining=%zu\n",
                        peer_ack, partial, transport->unacked_length);
            }
        }
    }

    fprintf(stdout,
            "LOCKDOWN_TLS_TCP_FLOW ack=%u window=%u unacked=%zu\n",
            transport->last_peer_ack, transport->last_peer_window,
            transport->unacked_length);
}

/* Emit one USBMux pseudo-TCP data segment. USBMux is a reliable USB
 * byte transport; it uses SEQ/ACK for stream flow control. We retain the last
 * segment and retry it on USB read timeouts because the peer ACK may be lost. */
static int lockdown_tls_send_segment_packet(
        struct lockdown_tls_transport *transport,
        uint32_t tcp_seq, const unsigned char *data, size_t length) {
    if (!transport || !data || length == 0 || length > sizeof(transport->unacked_segment))
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;

    size_t mux_length = 36 + length;
    unsigned char *packet = (unsigned char *)calloc(1, mux_length);
    if (!packet) return MBEDTLS_ERR_SSL_ALLOC_FAILED;

    put_be32(packet, 6);
    put_be32(packet + 4, (uint32_t)mux_length);
    put_be32(packet + 8, 0xfeedface);
    fprintf(stdout,
            "LOCKDOWN_TLS_MUX_TX host_tx_seq=%u host_rx_seq=%u tcp_seq=%u tcp_ack=%u bytes=%zu\n",
            transport->next_mux_packet_id, *transport->peer_mux_rx_ack,
            tcp_seq, *transport->recv_next, length);
    put_be16(packet + 12, transport->next_mux_packet_id++);
    put_be16(packet + 14, *transport->peer_mux_rx_ack);
    put_be16(packet + 16, transport->source_port);
    put_be16(packet + 18, transport->lockdown_port);
    put_be32(packet + 20, tcp_seq);
    put_be32(packet + 24, *transport->recv_next);
    packet[28] = 0x50;
    packet[29] = 0x10;
    put_be16(packet + 30, 0x0200);
    memcpy(packet + 36, data, length);

    int rc = send_packet(transport->handle, transport->endpoint_out,
                         packet, (int)mux_length);
    free(packet);
    if (rc != 0) {
        print_libusb_error("send Lockdown TLS TCP payload", rc);
        return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
    }
    return 0;
}

/* Wait for the peer's advertised TCP window to open. While waiting, preserve
 * any in-order TLS bytes received so the TLS layer can consume them later. */
static int lockdown_tls_wait_for_send_window(
        struct lockdown_tls_transport *transport) {
    if (!transport) return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    for (int attempt = 0; attempt < 32; ++attempt) {
        unsigned char frame[RX_CAPACITY];
        int transferred = 0;
        int rc = read_mux_tcp_packet(
            transport->handle, transport->endpoint_in, frame,
            (int)sizeof(frame), &transferred, transport->peer_mux_rx_ack,
            "wait for Lockdown TLS TCP window", 2000U, 16
        );
        if (rc != 0) {
            if (rc == LIBUSB_ERROR_TIMEOUT) {
                if (transport->unacked_length > 0 && transport->unacked_retries < 3) {
                    unsigned int retry = ++transport->unacked_retries;
                    fprintf(stdout,
                            "LOCKDOWN_TLS_TCP_RETRANSMIT retry=%u seq=%u bytes=%zu reason=usb_read_timeout\n",
                            retry, transport->unacked_seq, transport->unacked_length);
                    int resend_rc = lockdown_tls_send_segment_packet(
                        transport, transport->unacked_seq,
                        transport->unacked_segment, transport->unacked_length);
                    if (resend_rc != 0) return resend_rc;
                    continue;
                }
                fprintf(stdout,
                        "LOCKDOWN_TLS_WINDOW_WAIT timeout=1 unacked=%zu retries=%u action=%s\n",
                        transport->unacked_length, transport->unacked_retries,
                        transport->unacked_length ? "fail_after_retries" : "retry_write");
                return transport->unacked_length > 0
                    ? MBEDTLS_ERR_SSL_TIMEOUT
                    : MBEDTLS_ERR_SSL_WANT_WRITE;
            }
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }
        if (transferred < 36 || get_be32(frame) != 6 ||
            get_be32(frame + 8) != 0xfaceface)
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;

        uint32_t packet_length = get_be32(frame + 4);
        uint8_t tcp_header_length = (uint8_t)((frame[28] >> 4) * 4);
        if (tcp_header_length < 20 ||
            packet_length < (uint32_t)(16 + tcp_header_length) ||
            packet_length > (uint32_t)transferred)
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        if (get_be16(frame + 16) != transport->lockdown_port ||
            get_be16(frame + 18) != transport->source_port)
            continue;

        uint32_t peer_seq = get_be32(frame + 20);
        uint32_t peer_ack = get_be32(frame + 24);
        uint16_t peer_window_raw = get_be16(frame + 30);
        /* USBMux fake-TCP uses a fixed 8-bit window scale (256-byte units).
         * Upstream usbmuxd decodes this as ntohs(th_win) << 8. */
        uint32_t peer_window = (uint32_t)peer_window_raw << 8;
        uint8_t flags = frame[29];
        size_t payload_offset = 16 + tcp_header_length;
        size_t payload_length = packet_length - payload_offset;

        fprintf(stdout,
                "LOCKDOWN_TLS_WINDOW_RX device_tx_seq=%u device_rx_seq=%u seq=%u ack=%u expected_seq=%u window_raw=%u window_bytes=%u flags=0x%02x payload=%zu\n",
                get_be16(frame + 12), get_be16(frame + 14), peer_seq, peer_ack,
                *transport->recv_next, peer_window_raw, peer_window,
                flags, payload_length);
        if (payload_length > 0)
            lockdown_tls_log_record("RX_WINDOW", frame + payload_offset, payload_length);
        if (flags & 0x04) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_TCP_RST source=%u destination=%u seq=%u ack=%u flags=0x%02x\n",
                    get_be16(frame + 16), get_be16(frame + 18),
                    peer_seq, peer_ack, flags);
            return MBEDTLS_ERR_SSL_CONN_EOF;
        }
        if (flags & 0x01) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_TCP_FIN source=%u destination=%u seq=%u ack=%u flags=0x%02x payload=%zu expected_seq=%u\n",
                    get_be16(frame + 16), get_be16(frame + 18),
                    peer_seq, peer_ack, flags, payload_length, *transport->recv_next);
        }
        lockdown_tls_update_peer_flow(transport, peer_ack, peer_window);

        if (payload_length > 0 && peer_seq == *transport->recv_next) {
            size_t remaining = transport->pending_length > transport->pending_offset
                ? transport->pending_length - transport->pending_offset : 0;
            if (remaining + payload_length > sizeof(transport->pending))
                return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
            if (remaining > 0)
                memmove(transport->pending,
                        transport->pending + transport->pending_offset, remaining);
            memcpy(transport->pending + remaining,
                   frame + payload_offset, payload_length);
            transport->pending_offset = 0;
            transport->pending_length = remaining + payload_length;
            *transport->recv_next += (uint32_t)payload_length;
        }

        if (flags & 0x01) {
            uint32_t fin_seq = peer_seq + (uint32_t)payload_length;
            if (fin_seq == *transport->recv_next) {
                *transport->recv_next += 1;
                transport->peer_fin_received = 1;
                fprintf(stdout,
                        "LOCKDOWN_TLS_PEER_FIN accepted=1 source=send_window fin_seq=%u next_seq=%u payload=%zu\n",
                        fin_seq, *transport->recv_next, payload_length);
            } else {
                const char *reason = lockdown_tcp_seq_after(fin_seq, *transport->recv_next)
                    ? "out_of_order" : "duplicate";
                fprintf(stdout,
                        "LOCKDOWN_TLS_PEER_FIN accepted=0 source=send_window reason=%s fin_seq=%u next_seq=%u payload=%zu\n",
                        reason, fin_seq, *transport->recv_next, payload_length);
                rc = send_mux_tcp(
                    transport->handle, transport->endpoint_out,
                    transport->next_mux_packet_id++,
                    *transport->peer_mux_rx_ack, transport->source_port,
                    transport->lockdown_port, *transport->send_seq,
                    *transport->recv_next, 0x10
                );
                if (rc != 0) return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
                continue;
            }
        }

        if (payload_length > 0 || (flags & 0x01)) {
            rc = send_mux_tcp(
                transport->handle, transport->endpoint_out,
                transport->next_mux_packet_id++,
                *transport->peer_mux_rx_ack, transport->source_port,
                transport->lockdown_port, *transport->send_seq,
                *transport->recv_next, 0x10
            );
            if (rc != 0) return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }

        if (transport->peer_fin_received) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_BIO_SEND_CLOSED source=peer_fin unacked=%zu pending=%zu\n",
                    transport->unacked_length,
                    transport->pending_length - transport->pending_offset);
            return MBEDTLS_ERR_SSL_CONN_EOF;
        }

        uint32_t outstanding = transport->peer_ack_valid
            ? *transport->send_seq - transport->last_peer_ack : 0;
        if (transport->unacked_length == 0 &&
            transport->peer_ack_valid && transport->peer_window_valid &&
            outstanding < transport->last_peer_window)
            return 0;
    }
    return MBEDTLS_ERR_SSL_TIMEOUT;
}

static int lockdown_tls_send_tcp_payload(struct lockdown_tls_transport *transport,
                                         const unsigned char *data, size_t length) {
    if (!transport || (!data && length) || length > INT_MAX)
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    if (length == 0) return 0;
    if (transport->peer_fin_received) {
        fprintf(stdout, "LOCKDOWN_TLS_BIO_SEND_CLOSED source=peer_fin\n");
        return MBEDTLS_ERR_SSL_CONN_EOF;
    }
    const size_t max_segment = LOCKDOWN_TLS_MAX_SEGMENT_PAYLOAD;
    fprintf(stdout, "LOCKDOWN_TLS_SEGMENT_LIMIT payload=%zu frame_max=%zu\n",
            max_segment, max_segment + 36U);

    /* Stop-and-wait keeps exactly one retransmittable TCP segment in flight.
       This avoids overwriting bytes that have not yet been acknowledged when
       the peer advertises a very small receive window. */
    if (transport->unacked_length > 0) {
        int wait_rc = lockdown_tls_wait_for_send_window(transport);
        if (wait_rc != 0) return wait_rc;
        if (transport->unacked_length > 0)
            return MBEDTLS_ERR_SSL_WANT_WRITE;
    }

    size_t available = max_segment;
    if (transport->peer_ack_valid && transport->peer_window_valid) {
        uint32_t outstanding = *transport->send_seq - transport->last_peer_ack;
        if (outstanding >= transport->last_peer_window) {
            int wait_rc = lockdown_tls_wait_for_send_window(transport);
            if (wait_rc != 0) return wait_rc;
            outstanding = *transport->send_seq - transport->last_peer_ack;
        }
        if (outstanding >= transport->last_peer_window)
            return MBEDTLS_ERR_SSL_WANT_WRITE;
        available = (size_t)(transport->last_peer_window - outstanding);
        if (available > max_segment) available = max_segment;
    }

    size_t chunk = length < available ? length : available;
    if (chunk == 0) return MBEDTLS_ERR_SSL_WANT_WRITE;

    uint32_t segment_seq = *transport->send_seq;
    int rc = lockdown_tls_send_segment_packet(
        transport, segment_seq, data, chunk
    );
    if (rc != 0) return rc;

    memcpy(transport->unacked_segment, data, chunk);
    transport->unacked_seq = segment_seq;
    transport->unacked_length = chunk;
    transport->unacked_retries = 0;
    *transport->send_seq += (uint32_t)chunk;

    fprintf(stdout,
            "LOCKDOWN_TLS_TCP_SEGMENT_QUEUED seq=%u bytes=%zu window=%u\n",
            segment_seq, chunk,
            transport->peer_window_valid ? transport->last_peer_window : 0);
    return (int)chunk;
}
static int lockdown_tls_net_send(void *context, const unsigned char *buffer,
                                 size_t length) {
    struct lockdown_tls_transport *transport =
        (struct lockdown_tls_transport *)context;
    if (!transport || (!buffer && length) || length > INT_MAX)
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    if (length == 0) return 0;
    lockdown_tls_log_record("TX", buffer, length);
    if (transport->socket_fd >= 0) {
        ssize_t sent;
        do {
            sent = send(transport->socket_fd, buffer, length, MSG_NOSIGNAL);
        } while (sent < 0 && errno == EINTR);
        if (sent < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK)
                return MBEDTLS_ERR_SSL_WANT_WRITE;
            fprintf(stdout, "LOCKDOWN_TLS_SOCKET_SEND_FAILED errno=%d\n", errno);
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }
        fprintf(stdout, "LOCKDOWN_TLS_SOCKET_TX bytes=%zd requested=%zu\n", sent, length);
        return (int)sent;
    }
    int rc = lockdown_tls_send_tcp_payload(transport, buffer, length);
    if (rc > 0) {
        fprintf(stdout, "LOCKDOWN_TLS_BIO_SEND accepted=%d requested=%zu\n", rc, length);
        return rc;
    }
    return rc;
}

static int lockdown_tls_net_recv(void *context, unsigned char *buffer,
                                 size_t length) {
    struct lockdown_tls_transport *transport =
        (struct lockdown_tls_transport *)context;
    if (!transport || !buffer || length == 0)
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;

    if (transport->socket_fd >= 0) {
        ssize_t received;
        do {
            received = recv(transport->socket_fd, buffer, length, 0);
        } while (received < 0 && errno == EINTR);
        if (received > 0) {
            lockdown_tls_log_record("RX", buffer, (size_t)received);
            fprintf(stdout, "LOCKDOWN_TLS_SOCKET_RX bytes=%zd\n", received);
            return (int)received;
        }
        if (received == 0) {
            fprintf(stdout, "LOCKDOWN_TLS_SOCKET_EOF\n");
            return 0;
        }
        if (errno == EAGAIN || errno == EWOULDBLOCK)
            return MBEDTLS_ERR_SSL_WANT_READ;
        fprintf(stdout, "LOCKDOWN_TLS_SOCKET_RECV_FAILED errno=%d\n", errno);
        return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
    }

    if (transport->pending_offset < transport->pending_length) {
        size_t available = transport->pending_length - transport->pending_offset;
        size_t copied = available < length ? available : length;
        memcpy(buffer, transport->pending + transport->pending_offset, copied);
        transport->pending_offset += copied;
        if (transport->pending_offset == transport->pending_length) {
            transport->pending_offset = 0;
            transport->pending_length = 0;
        }
        return (int)copied;
    }
    if (transport->peer_fin_received) {
        if (!transport->peer_fin_eof_reported) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_BIO_RECV_EOF source=tcp_fin pending=0 next_seq=%u\n",
                    *transport->recv_next);
            transport->peer_fin_eof_reported = 1;
        }
        return 0;
    }

    unsigned char frame[RX_CAPACITY];
    int max_attempts = transport->nonblocking_reads ? 1 : 48;
    for (int attempt = 0; attempt < max_attempts; ++attempt) {
        int transferred = 0;
        int rc = read_mux_tcp_packet(transport->handle, transport->endpoint_in, frame,
            (int)sizeof(frame), &transferred, transport->peer_mux_rx_ack,
            "read Lockdown TLS TCP payload", 2000U, 16);
        if (rc != 0) {
            if (transport->nonblocking_reads && rc == LIBUSB_ERROR_TIMEOUT)
                return MBEDTLS_ERR_SSL_WANT_READ;
            fprintf(stderr, "LOCKDOWN_TLS_TRANSPORT_READ_FAILED rc=%d\n", rc);
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }
        if (transferred < 36 || get_be32(frame) != 6 ||
            get_be32(frame + 8) != 0xfaceface) {
            fprintf(stdout, "LOCKDOWN_TLS_TRANSPORT_BAD_FRAME bytes=%d\n", transferred);
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }

        uint32_t packet_length = get_be32(frame + 4);
        uint8_t tcp_header_length = (uint8_t)((frame[28] >> 4) * 4);
        if (tcp_header_length < 20 ||
            packet_length < (uint32_t)(16 + tcp_header_length) ||
            packet_length > (uint32_t)transferred) {
            fprintf(stdout, "LOCKDOWN_TLS_TRANSPORT_BAD_TCP_HEADER\n");
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }

        uint32_t peer_seq = get_be32(frame + 20);
        uint32_t peer_ack = get_be32(frame + 24);
        uint16_t peer_window_raw = get_be16(frame + 30);
        /* USBMux fake-TCP uses a fixed 8-bit window scale (256-byte units).
         * Upstream usbmuxd decodes this as ntohs(th_win) << 8. */
        uint32_t peer_window = (uint32_t)peer_window_raw << 8;
        uint8_t flags = frame[29];
        size_t payload_offset = 16 + tcp_header_length;
        size_t payload_length = packet_length - payload_offset;
        lockdown_tls_update_peer_flow(transport, peer_ack, peer_window);
        fprintf(stdout,
                "LOCKDOWN_TLS_MUX_RX device_tx_seq=%u device_rx_seq=%u tcp_seq=%u peer_ack=%u expected_seq=%u peer_window_raw=%u peer_window_bytes=%u flags=0x%02x payload=%zu\n",
                get_be16(frame + 12), get_be16(frame + 14), peer_seq, peer_ack,
                *transport->recv_next, peer_window_raw, peer_window, flags, payload_length);
        if (payload_length > 0)
            lockdown_tls_log_record("RX", frame + payload_offset, payload_length);
        if (get_be16(frame + 16) != transport->lockdown_port ||
            get_be16(frame + 18) != transport->source_port) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_TRANSPORT_WRONG_TUPLE source=%u destination=%u\n",
                    get_be16(frame + 16), get_be16(frame + 18));
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }
        if (flags & 0x04) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_TRANSPORT_TCP_RESET packet_id=%u seq=%u ack=%u expected_seq=%u window_raw=%u flags=0x%02x\n",
                    get_be16(frame + 12), peer_seq, peer_ack,
                    *transport->recv_next, peer_window_raw, flags);
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }
        if (flags & 0x01) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_TRANSPORT_TCP_FIN packet_id=%u seq=%u ack=%u expected_seq=%u payload=%zu\n",
                    get_be16(frame + 12), peer_seq, peer_ack,
                    *transport->recv_next, payload_length);
        }

        /* TCP sequence numbers cover payload bytes first and FIN afterwards.
           Duplicate/out-of-order segments must be acknowledged without
           advancing recv_next or feeding duplicate bytes into the TLS stream. */
        if (payload_length > 0) {
            if (peer_seq != *transport->recv_next) {
                rc = send_mux_tcp(transport->handle, transport->endpoint_out,
                                  transport->next_mux_packet_id++,
                                  *transport->peer_mux_rx_ack, transport->source_port,
                                  transport->lockdown_port, *transport->send_seq,
                                  *transport->recv_next, 0x10);
                if (rc != 0) {
                    print_libusb_error("acknowledge duplicate/out-of-order TLS segment", rc);
                    return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
                }
                continue;
            }
            if (payload_length > sizeof(transport->pending)) {
                fprintf(stdout, "LOCKDOWN_TLS_TRANSPORT_SEGMENT_TOO_LARGE bytes=%zu\n", payload_length);
                return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
            }
            memcpy(transport->pending, frame + payload_offset, payload_length);
            transport->pending_length = payload_length;
            *transport->recv_next += (uint32_t)payload_length;
        }

        if (flags & 0x01) {
            uint32_t fin_seq = peer_seq + (uint32_t)payload_length;
            if (fin_seq == *transport->recv_next) {
                *transport->recv_next += 1;
                transport->peer_fin_received = 1;
                fprintf(stdout,
                        "LOCKDOWN_TLS_PEER_FIN accepted=1 source=recv fin_seq=%u next_seq=%u payload=%zu\n",
                        fin_seq, *transport->recv_next, payload_length);
            } else {
                const char *reason = lockdown_tcp_seq_after(fin_seq, *transport->recv_next)
                    ? "out_of_order" : "duplicate";
                fprintf(stdout,
                        "LOCKDOWN_TLS_PEER_FIN accepted=0 source=recv reason=%s fin_seq=%u next_seq=%u payload=%zu\n",
                        reason, fin_seq, *transport->recv_next, payload_length);
                rc = send_mux_tcp(transport->handle, transport->endpoint_out,
                                  transport->next_mux_packet_id++,
                                  *transport->peer_mux_rx_ack, transport->source_port,
                                  transport->lockdown_port, *transport->send_seq,
                                  *transport->recv_next, 0x10);
                if (rc != 0) return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
                continue;
            }
        }

        if (payload_length > 0 || (flags & 0x01)) {
            fprintf(stdout, "LOCKDOWN_TLS_MUX_ACK packet_id=%u tcp_ack=%u\n",
                    transport->next_mux_packet_id, *transport->recv_next);
            rc = send_mux_tcp(transport->handle, transport->endpoint_out,
                              transport->next_mux_packet_id++,
                              *transport->peer_mux_rx_ack, transport->source_port,
                              transport->lockdown_port, *transport->send_seq,
                              *transport->recv_next, 0x10);
            if (rc != 0) {
                print_libusb_error("acknowledge Lockdown TLS TCP payload", rc);
                return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
            }
        }
        if (transport->pending_length > 0) {
            size_t copied = transport->pending_length < length
                ? transport->pending_length : length;
            memcpy(buffer, transport->pending, copied);
            transport->pending_offset = copied;
            if (transport->pending_offset == transport->pending_length) {
                transport->pending_offset = 0;
                transport->pending_length = 0;
            }
            return (int)copied;
        }
        if (transport->peer_fin_received) {
            if (!transport->peer_fin_eof_reported) {
                fprintf(stdout,
                        "LOCKDOWN_TLS_BIO_RECV_EOF source=tcp_fin pending=0 next_seq=%u\n",
                        *transport->recv_next);
                transport->peer_fin_eof_reported = 1;
            }
            return 0;
        }
    }
    return transport->nonblocking_reads ? MBEDTLS_ERR_SSL_WANT_READ : MBEDTLS_ERR_SSL_TIMEOUT;
}

static int lockdown_mux_read_exact(struct lockdown_tls_transport *transport,
                                    unsigned char *data, size_t length) {
    if (!transport || (!data && length)) return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    size_t offset = 0;
    while (offset < length) {
        int rc = lockdown_tls_net_recv(transport, data + offset, length - offset);
        if (rc > 0) {
            offset += (size_t)rc;
            continue;
        }
        if (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE)
            continue;
        return rc == 0 ? MBEDTLS_ERR_SSL_CONN_EOF : rc;
    }
    return 0;
}

static int lockdown_bytes_contain(const unsigned char *data, size_t length,
                                  const char *needle) {
    if (!data || !needle) return 0;
    size_t needle_length = strlen(needle);
    if (needle_length == 0 || needle_length > length) return 0;
    for (size_t i = 0; i <= length - needle_length; ++i) {
        if (memcmp(data + i, needle, needle_length) == 0) return 1;
    }
    return 0;
}

static int lockdown_tls_read_file(const char *path, char **out,
                                  size_t *out_length) {
    if (!path || !*path || !out || !out_length) return -1;
    FILE *file = fopen(path, "rb");
    if (!file) return -1;
    if (fseek(file, 0, SEEK_END) != 0) { fclose(file); return -1; }
    long length = ftell(file);
    if (length <= 0 || length > 32768) { fclose(file); return -1; }
    rewind(file);
    char *buffer = (char *)calloc(1, (size_t)length + 1);
    if (!buffer) { fclose(file); return -1; }
    size_t got = fread(buffer, 1, (size_t)length, file);
    fclose(file);
    if (got != (size_t)length) {
        memset(buffer, 0, (size_t)length + 1);
        free(buffer);
        return -1;
    }
    *out = buffer;
    *out_length = got;
    return 0;
}

static void lockdown_tls_session_free(struct lockdown_tls_session *session) {
    if (!session) return;
    mbedtls_ssl_free(&session->ssl);
    mbedtls_ssl_config_free(&session->config);
    mbedtls_x509_crt_free(&session->client_certificate);
    mbedtls_pk_free(&session->client_private_key);
    mbedtls_ctr_drbg_free(&session->ctr_drbg);
    mbedtls_entropy_free(&session->entropy);
}


static int lockdown_tls_enable(struct lockdown_tls_session *session,
                               libusb_device_handle *handle,
                               uint8_t endpoint_in, uint8_t endpoint_out,
                               uint16_t *peer_mux_rx_ack, uint16_t source_port,
                               uint16_t lockdown_port, uint32_t *send_seq,
                               uint32_t *recv_next, uint16_t initial_packet_id,
                               const char *credentials_path) {
    if (!session) return -1;
    memset(session, 0, sizeof(*session));
    mbedtls_ssl_init(&session->ssl);
    mbedtls_ssl_config_init(&session->config);
    mbedtls_entropy_init(&session->entropy);
    mbedtls_ctr_drbg_init(&session->ctr_drbg);
    mbedtls_x509_crt_init(&session->client_certificate);
    mbedtls_pk_init(&session->client_private_key);
    if (!credentials_path || !*credentials_path) {
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_CREDENTIALS_MISSING\n");
        return -1;
    }

    char *credentials = NULL;
    size_t credentials_length = 0;
    if (lockdown_tls_read_file(credentials_path, &credentials, &credentials_length) != 0) {
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_CREDENTIALS_FILE_UNREADABLE\n");
        return -1;
    }

    fprintf(stdout, "LOCKDOWN_TLS_CREDENTIALS_SELECTED certificate=RootCertificate private_key=RootPrivateKey\n");
    const char *cert_start = strstr(credentials, "-----BEGIN CERTIFICATE-----");
    const char *cert_end = cert_start ? strstr(cert_start, "-----END CERTIFICATE-----") : NULL;

    /* PairRecords normally carry PKCS#8 PRIVATE KEY data. Also accept the
       PKCS#1 RSA and SEC1 EC PEM labels used by other pairing-record exporters.
       mbedTLS parses the DER payload independent of the PEM label. */
    const char *key_begin_marker = "-----BEGIN PRIVATE KEY-----";
    const char *key_end_marker = "-----END PRIVATE KEY-----";
    const char *key_start = strstr(credentials, key_begin_marker);
    const char *key_end = key_start ? strstr(key_start, key_end_marker) : NULL;
    if (!key_start || !key_end) {
        key_begin_marker = "-----BEGIN RSA PRIVATE KEY-----";
        key_end_marker = "-----END RSA PRIVATE KEY-----";
        key_start = strstr(credentials, key_begin_marker);
        key_end = key_start ? strstr(key_start, key_end_marker) : NULL;
    }
    if (!key_start || !key_end) {
        key_begin_marker = "-----BEGIN EC PRIVATE KEY-----";
        key_end_marker = "-----END EC PRIVATE KEY-----";
        key_start = strstr(credentials, key_begin_marker);
        key_end = key_start ? strstr(key_start, key_end_marker) : NULL;
    }
    if (!cert_start || !cert_end || !key_start || !key_end) {
        memset(credentials, 0, credentials_length);
        free(credentials);
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_PEM_FIELDS_MISSING\n");
        return -1;
    }

    size_t cert_length = (size_t)(cert_end + strlen("-----END CERTIFICATE-----") - cert_start);
    char *certificate_pem = (char *)calloc(1, cert_length + 2);
    size_t key_length = (size_t)(key_end + strlen(key_end_marker) - key_start);
    char *private_key_pem = (char *)calloc(1, key_length + 2);
    if (!certificate_pem || !private_key_pem) {
        free(certificate_pem);
        free(private_key_pem);
        memset(credentials, 0, credentials_length);
        free(credentials);
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_PEM_ALLOC_FAILED\n");
        return -1;
    }
    memcpy(certificate_pem, cert_start, cert_length);
    certificate_pem[cert_length] = '\n';
    memcpy(private_key_pem, key_start, key_length);
    private_key_pem[key_length] = '\n';

    int rc = mbedtls_ctr_drbg_seed(
        &session->ctr_drbg, mbedtls_entropy_func, &session->entropy,
        (const unsigned char *)"DroidTools Lockdown TLS", 23
    );
    if (rc == 0) {
        rc = mbedtls_x509_crt_parse(
            &session->client_certificate,
            (const unsigned char *)certificate_pem, cert_length + 2
        );
    }
    if (rc == 0) {
        rc = mbedtls_pk_parse_key(
            &session->client_private_key,
            (const unsigned char *)private_key_pem, key_length + 2,
            NULL, 0, mbedtls_ctr_drbg_random, &session->ctr_drbg
        );
    }

    memset(credentials, 0, credentials_length);
    memset(certificate_pem, 0, cert_length + 2);
    memset(private_key_pem, 0, key_length + 2);
    free(credentials);
    free(certificate_pem);
    free(private_key_pem);

    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=CREDENTIAL_PARSE_ERROR code=%d\n", rc);
        return rc;
    }

    rc = mbedtls_pk_check_pair(&session->client_certificate.pk,
                               &session->client_private_key,
                               mbedtls_ctr_drbg_random, &session->ctr_drbg);
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_CERT_KEY_MISMATCH code=%d\n", rc);
        return rc;
    }
    fprintf(stdout, "LOCKDOWN_TLS_CERT_KEY_MATCH_OK identity=RootCertificate+RootPrivateKey\n");

    rc = mbedtls_ssl_config_defaults(
        &session->config, MBEDTLS_SSL_IS_CLIENT,
        MBEDTLS_SSL_TRANSPORT_STREAM, MBEDTLS_SSL_PRESET_DEFAULT
    );
    if (rc == 0) {
        mbedtls_ssl_conf_rng(&session->config, mbedtls_ctr_drbg_random, &session->ctr_drbg);
        /* The PairRecord adapter supplies RootCertificate and RootPrivateKey
           as the TLS client identity, matching libimobiledevice's Lockdown path.
           Lockdown's peer certificate is not PKI-verified by this transport. */
        mbedtls_ssl_conf_authmode(&session->config, MBEDTLS_SSL_VERIFY_NONE);
        /* Keep verbose MbedTLS trace output disabled: internal crypto state
           can include ephemeral secrets and should not enter exported logs. */
        rc = mbedtls_ssl_conf_own_cert(
            &session->config, &session->client_certificate,
            &session->client_private_key
        );
    }
    if (rc == 0) rc = mbedtls_ssl_setup(&session->ssl, &session->config);
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_CONFIG_ERROR code=%d\n", rc);
        return rc;
    }

    session->transport.socket_fd = lockdown_tls_socket_fd;
    if (session->transport.socket_fd >= 0) {
        fprintf(stdout, "LOCKDOWN_TLS_TRANSPORT backend=upstream-iproxy-tcp\n");
    } else {
        session->transport.handle = handle;
        session->transport.endpoint_in = endpoint_in;
        session->transport.endpoint_out = endpoint_out;
        session->transport.peer_mux_rx_ack = peer_mux_rx_ack;
        session->transport.source_port = source_port;
        session->transport.lockdown_port = lockdown_port;
        session->transport.send_seq = send_seq;
        session->transport.recv_next = recv_next;
        session->transport.next_mux_packet_id = initial_packet_id;
        if (lockdown_last_peer_tcp_flow_valid &&
            !lockdown_tcp_seq_after(lockdown_last_peer_tcp_ack, *send_seq)) {
            session->transport.last_peer_ack = lockdown_last_peer_tcp_ack;
            session->transport.last_peer_window = lockdown_last_peer_tcp_window;
            session->transport.peer_ack_valid = 1;
            session->transport.peer_window_valid = 1;
        }
        fprintf(stdout,
                "LOCKDOWN_TLS_INITIAL_PEER_FLOW valid=%d ack=%u send_seq=%u window_raw=%u window_bytes=%u outstanding=%u\n",
                session->transport.peer_ack_valid,
                session->transport.last_peer_ack, *send_seq,
                lockdown_last_peer_tcp_window_raw,
                session->transport.last_peer_window,
                *send_seq - session->transport.last_peer_ack);
    }
    mbedtls_ssl_set_bio(&session->ssl, &session->transport,
                        lockdown_tls_net_send, lockdown_tls_net_recv, NULL);

    fprintf(stdout, "LOCKDOWN_TLS_CONFIG backend=mbedtls version=%s profile=default\n",
            MBEDTLS_VERSION_STRING);
    for (int attempt = 0; attempt < 12; ++attempt) {
        rc = mbedtls_ssl_handshake(&session->ssl);
        fprintf(stdout,
                "LOCKDOWN_TLS_HANDSHAKE_STEP attempt=%d rc=%d peer_fin=%d pending=%zu unacked=%zu\n",
                attempt + 1, rc, session->transport.peer_fin_received,
                session->transport.pending_length - session->transport.pending_offset,
                session->transport.unacked_length);
        if (rc == 0) {
            fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_OK version=%s cipher=%s\n",
                    mbedtls_ssl_get_version(&session->ssl),
                    mbedtls_ssl_get_ciphersuite(&session->ssl));
            return 0;
        }
        if (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE)
            continue;
        char error_description[256] = {0};
        mbedtls_strerror(rc, error_description, sizeof(error_description));
        if (rc == MBEDTLS_ERR_SSL_TIMEOUT &&
            session->transport.unacked_length > 0) {
            fprintf(stdout,
                    "LOCKDOWN_TLS_TCP_ACK_TIMEOUT seq=%u bytes=%zu retries=%u retransmission=bounded\n",
                    session->transport.unacked_seq,
                    session->transport.unacked_length,
                    session->transport.unacked_retries);
            fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_TCP_ACK_TIMEOUT\n");
            return rc;
        }
        fprintf(stdout,
                "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_HANDSHAKE_ERROR code=%d detail=%s\n",
                rc, error_description[0] ? error_description : "no MbedTLS description");
        return rc;
    }

    fprintf(stdout, "LOCKDOWN_TLS_HANDSHAKE_FAILED reason=TLS_HANDSHAKE_RETRY_LIMIT\n");
    return MBEDTLS_ERR_SSL_TIMEOUT;
}

static int lockdown_tls_write_all(mbedtls_ssl_context *ssl,
                                  const unsigned char *data, size_t length) {
    size_t offset = 0;
    while (offset < length) {
        int rc = mbedtls_ssl_write(ssl, data + offset, length - offset);
        if (rc > 0) {
            offset += (size_t)rc;
            continue;
        }
        if (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE)
            continue;
        return rc == 0 ? MBEDTLS_ERR_SSL_INTERNAL_ERROR : rc;
    }
    return 0;
}

static int mobilebackup2_proxy_output_fd = -1;

static int mobilebackup2_write_binary_output(const unsigned char *data, size_t length) {
    if (mobilebackup2_proxy_output_fd < 0 || (!data && length))
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    size_t offset = 0;
    while (offset < length) {
        ssize_t written = write(mobilebackup2_proxy_output_fd, data + offset, length - offset);
        if (written > 0) { offset += (size_t)written; continue; }
        if (written < 0 && errno == EINTR) continue;
        return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
    }
    return 0;
}

/* Binary stdin/stdout bridge over an already-established service TLS session.
 * The bridge does not construct or send a Restore request. */
static int mobilebackup2_proxy_stream(struct lockdown_tls_session *service_tls) {
    if (!service_tls || mobilebackup2_proxy_output_fd < 0)
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    service_tls->transport.nonblocking_reads = 1;
    fprintf(stderr, "MOBILEBACKUP2_PROXY_READY protocol=MobileBackup2 ssl=1\n");
    fflush(stderr);
    unsigned char device_bytes[16 * 1024];
    unsigned char host_bytes[16 * 1024];
    for (;;) {
        int read_rc = mbedtls_ssl_read(&service_tls->ssl, device_bytes, sizeof(device_bytes));
        if (read_rc > 0) {
            int out_rc = mobilebackup2_write_binary_output(device_bytes, (size_t)read_rc);
            if (out_rc != 0) return out_rc;
        } else if (read_rc == 0 || read_rc == MBEDTLS_ERR_SSL_CONN_EOF) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_REMOTE_CLOSED\n");
            return 0;
        } else if (read_rc != MBEDTLS_ERR_SSL_WANT_READ &&
                   read_rc != MBEDTLS_ERR_SSL_WANT_WRITE) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=tls_read code=%d\n", read_rc);
            return read_rc;
        }

        struct pollfd input_fd;
        memset(&input_fd, 0, sizeof(input_fd));
        input_fd.fd = STDIN_FILENO;
        input_fd.events = POLLIN | POLLHUP;
        int poll_rc = poll(&input_fd, 1, 0);
        if (poll_rc < 0) {
            if (errno == EINTR) continue;
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=stdin_poll errno=%d\n", errno);
            return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
        }
        if (poll_rc > 0 && (input_fd.revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t received = read(STDIN_FILENO, host_bytes, sizeof(host_bytes));
            if (received == 0) {
                fprintf(stderr, "MOBILEBACKUP2_PROXY_HOST_CLOSED\n");
                (void)mbedtls_ssl_close_notify(&service_tls->ssl);
                return 0;
            }
            if (received < 0) {
                if (errno == EINTR || errno == EAGAIN) continue;
                fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=stdin_read errno=%d\n", errno);
                return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
            }
            size_t offset = 0;
            while (offset < (size_t)received) {
                int write_rc = mbedtls_ssl_write(&service_tls->ssl, host_bytes + offset,
                                                 (size_t)received - offset);
                if (write_rc > 0) { offset += (size_t)write_rc; continue; }
                if (write_rc == MBEDTLS_ERR_SSL_WANT_WRITE) continue;
                if (write_rc == MBEDTLS_ERR_SSL_WANT_READ) {
                    int pending_rc = mbedtls_ssl_read(&service_tls->ssl,
                                                      device_bytes, sizeof(device_bytes));
                    if (pending_rc > 0) {
                        int out_rc = mobilebackup2_write_binary_output(device_bytes, (size_t)pending_rc);
                        if (out_rc != 0) return out_rc;
                        continue;
                    }
                    if (pending_rc == MBEDTLS_ERR_SSL_WANT_READ ||
                        pending_rc == MBEDTLS_ERR_SSL_WANT_WRITE) continue;
                    fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=tls_read_during_write code=%d\n",
                            pending_rc);
                    return pending_rc;
                }
                fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=tls_write code=%d\n", write_rc);
                return write_rc;
            }
        }
    }
}

static int lockdown_tls_read_exact(mbedtls_ssl_context *ssl,
                                   unsigned char *data, size_t length) {
    size_t offset = 0;
    while (offset < length) {
        int rc = mbedtls_ssl_read(ssl, data + offset, length - offset);
        if (rc > 0) {
            offset += (size_t)rc;
            continue;
        }
        if (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE)
            continue;
        return rc == 0 ? MBEDTLS_ERR_SSL_CONN_EOF : rc;
    }
    return 0;
}

static int lockdown_exchange_xml_tls(mbedtls_ssl_context *ssl,
                                     const char *plist_xml,
                                     char *out, size_t out_capacity) {
    if (!ssl || !plist_xml || !out || out_capacity < 2) return -1;
    size_t plist_length = strlen(plist_xml);
    if (plist_length == 0 || plist_length > LOCKDOWN_STREAM_CAPACITY ||
        plist_length > UINT32_MAX) return -1;

    unsigned char length_prefix[4];
    put_be32(length_prefix, (uint32_t)plist_length);
    int rc = lockdown_tls_write_all(ssl, length_prefix, sizeof(length_prefix));
    if (rc == 0) rc = lockdown_tls_write_all(
        ssl, (const unsigned char *)plist_xml, plist_length
    );
    if (rc != 0) return rc;

    rc = lockdown_tls_read_exact(ssl, length_prefix, sizeof(length_prefix));
    if (rc != 0) return rc;
    uint32_t response_length = get_be32(length_prefix);
    if (response_length == 0 || (size_t)response_length + 1 > out_capacity ||
        response_length > LOCKDOWN_STREAM_CAPACITY) {
        return MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
    }
    rc = lockdown_tls_read_exact(ssl, (unsigned char *)out, response_length);
    if (rc != 0) return rc;
    out[response_length] = '\0';
    return 0;
}

static int lockdown_tls_get_dictionary_values(mbedtls_ssl_context *ssl,
                                              const char *domain) {
    char request[1024];
    if (domain && domain[0]) {
        int n = snprintf(request, sizeof(request),
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            "<plist version=\"1.0\"><dict>"
            "<key>Label</key><string>DroidTools</string>"
            "<key>Request</key><string>GetValue</string>"
            "<key>Domain</key><string>%s</string>"
            "</dict></plist>", domain);
        if (n <= 0 || (size_t)n >= sizeof(request)) return -1;
    } else {
        snprintf(request, sizeof(request),
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            "<plist version=\"1.0\"><dict>"
            "<key>Label</key><string>DroidTools</string>"
            "<key>Request</key><string>GetValue</string>"
            "</dict></plist>");
    }

    char response[LOCKDOWN_STREAM_CAPACITY + 1];
    int rc = lockdown_exchange_xml_tls(ssl, request, response, sizeof(response));
    char domain_prefix[256];
    const char *prefix = "LOCKDOWN_GETVALUE";
    if (domain && *domain) {
        snprintf(domain_prefix, sizeof(domain_prefix),
                 "LOCKDOWN_GETVALUE_DOMAIN domain=%s", domain);
        prefix = domain_prefix;
    }
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_TLS_GETVALUE_DICTIONARY_FAILED domain=%s code=%d\n",
                domain && *domain ? domain : "default", rc);
        return rc;
    }
    int count = lockdown_log_value_dictionary(response, prefix);
    fprintf(stdout, "LOCKDOWN_TLS_GETVALUE_DICTIONARY_OK domain=%s count=%d\n",
            domain && *domain ? domain : "default", count);
    return count > 0 ? 0 : 1;
}

static int lockdown_tls_get_value(mbedtls_ssl_context *ssl, const char *key) {
    char request[768];
    int n = snprintf(request, sizeof(request),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>GetValue</string>"
        "<key>Key</key><string>%s</string>"
        "</dict></plist>", key);
    if (n <= 0 || (size_t)n >= sizeof(request)) return -1;

    char response[8192];
    int rc = lockdown_exchange_xml_tls(ssl, request, response, sizeof(response));
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_GETVALUE key=%s tls_error=%d\n", key, rc);
        return rc;
    }
    const char *error_key = strstr(response, "<key>Error</key>");
    if (error_key) {
        const char *error_value = strstr(error_key, "<string>");
        if (error_value) {
            error_value += 8;
            const char *end = strstr(error_value, "</string>");
            if (end) fprintf(stdout, "LOCKDOWN_GETVALUE key=%s error=%.*s\n",
                             key, (int)(end - error_value), error_value);
        }
        return 1;
    }
    const char *value_key = strstr(response, "<key>Value</key>");
    if (!value_key) return 1;

    const char *types[] = {"string", "integer", "real", "date"};
    const char *type = NULL, *value_start = NULL, *value_end = NULL;
    for (size_t i = 0; i < sizeof(types) / sizeof(types[0]); ++i) {
        char open[32], close[32];
        snprintf(open, sizeof(open), "<%s>", types[i]);
        snprintf(close, sizeof(close), "</%s>", types[i]);
        value_start = strstr(value_key, open);
        value_end = value_start ? strstr(value_start + strlen(open), close) : NULL;
        if (value_start && value_end) {
            type = types[i];
            value_start += strlen(open);
            break;
        }
    }
    if (type && value_start && value_end) {
        char value[1024];
        lockdown_xml_text(value_start, (size_t)(value_end - value_start),
                          value, sizeof(value));
        if (strcmp(key, "UniqueDeviceID") == 0) {
            fprintf(stdout, "LOCKDOWN_GETVALUE key=UniqueDeviceID value=hidden\n");
            fprintf(stdout, "DROIDTOOLS_PRIVATE_UDID=%s\n", value);
        } else {
            fprintf(stdout, "LOCKDOWN_GETVALUE key=%s type=%s value=%s\n",
                    key, type, value);
        }
        return 0;
    }
    if (strstr(value_key, "<true/>") || strstr(value_key, "<true />")) {
        fprintf(stdout, "LOCKDOWN_GETVALUE key=%s type=bool value=true\n", key);
        return 0;
    }
    if (strstr(value_key, "<false/>") || strstr(value_key, "<false />")) {
        fprintf(stdout, "LOCKDOWN_GETVALUE key=%s type=bool value=false\n", key);
        return 0;
    }
    fprintf(stdout, "LOCKDOWN_GETVALUE key=%s returned_non_scalar_or_unavailable\n", key);
    return 1;
}

static int lockdown_tls_probe_known_values(mbedtls_ssl_context *ssl, size_t *out_total) {
    static const char *keys[] = {
        "DeviceName", "DeviceClass", "ProductName", "ProductType", "BuildVersion",
        "HardwareModel", "HardwarePlatform", "ModelNumber", "RegionInfo",
        "BoardId", "ChipID", "UniqueChipID", "CPUArchitecture", "ProductionSOC", "HasSiDP",
        "SerialNumber", "InternationalMobileEquipmentIdentity",
        "InternationalMobileEquipmentIdentity2", "MobileEquipmentIdentifier", "MEID",
        "DeviceColor", "DeviceRGBColor", "DeviceColorMapPolicy",
        "DeviceEnclosureColor", "DeviceEnclosureRGBColor", "DeviceBackingColor",
        "DeviceBackGlassMaterial", "DeviceCoverGlassColor", "DeviceCoverGlassMaterial",
        "DeviceHousingColor", "DeviceHousingColorUncooked", "DeviceStingHousingColor",
        "DeviceEnclosureMaterial", "BatteryCurrentCapacity", "CurrentCapacity",
        "BatteryIsCharging", "IsCharging", "BatteryHealth", "CycleCount",
        "BatteryCycleCount", "MaximumCapacityPercent", "MaximumCapacity",
        "DesignCapacity", "NominalChargeCapacity", "BatteryDesignCapacity",
        "AppleRawMaxCapacity", "AppleRawCurrentCapacity", "BatteryHealthMetric",
        "BasebandVersion", "BasebandSerialNumber", "WiFiAddress",
        "BluetoothAddress", "EthernetAddress", "TelephonyCapability",
        "ActivationState", "FMMEnabled", "PasswordProtected",
        "TotalDataCapacity", "TotalDataAvailable", "UniqueDeviceID",
        "ProductVersion", "TotalDiskCapacity", "TotalDiskAvailable",
        "DeviceCapacity", "AvailableCapacity", "BatteryPercent",
        "BatteryVoltage", "BatteryTemperature", "BatterySerialNumber",
        "BatteryManufactureDate", "CarrierBundleVersion", "CarrierBundleIdentifier",
        "SIMStatus", "SIMTrayStatus", "InternationalMobileEquipmentIdentity3"
    };
    const size_t total = sizeof(keys) / sizeof(keys[0]);
    if (out_total) *out_total = total;
    int successes = 0;
    for (size_t i = 0; i < total; ++i) {
        if (lockdown_tls_get_value(ssl, keys[i]) == 0) successes++;
    }
    fprintf(stdout, "LOCKDOWN_KNOWN_VALUE_PROBE_RESULT success=%d total=%zu\n",
            successes, total);
    return successes;
}

/* Find the end of one plist array/dictionary, including nested containers. */
static const char *lockdown_skip_container(const char *start, const char *tag) {
    char open_tag[24], close_tag[24];
    snprintf(open_tag, sizeof(open_tag), "<%s>", tag);
    snprintf(close_tag, sizeof(close_tag), "</%s>", tag);
    const size_t open_length = strlen(open_tag);
    const size_t close_length = strlen(close_tag);
    const char *cursor = start;
    int depth = 0;
    while (*cursor) {
        const char *open = strstr(cursor, open_tag);
        const char *close = strstr(cursor, close_tag);
        if (!close) return NULL;
        if (open && open < close) {
            depth++;
            cursor = open + open_length;
        } else {
            depth--;
            cursor = close + close_length;
            if (depth == 0) return cursor;
        }
    }
    return NULL;
}

/* Log the top-level entries of a GetValue response dictionary. Scalar values
 * are preserved; compound values and binary data are represented by type/size. */
static int lockdown_log_value_dictionary(const char *xml, const char *prefix) {
    if (!xml || !prefix) return 0;
    const char *value_key = strstr(xml, "<key>Value</key>");
    const char *dict = value_key ? strstr(value_key, "<dict>") : NULL;
    if (!dict) return 0;

    int count = 0;
    const char *cursor = dict + strlen("<dict>");
    while (*cursor) {
        while (*cursor == ' ' || *cursor == '\r' || *cursor == '\n' || *cursor == '\t') cursor++;
        if (!strncmp(cursor, "</dict>", 7)) break;
        if (strncmp(cursor, "<key>", 5)) {
            const char *next = strchr(cursor, '<');
            if (!next || next == cursor) break;
            cursor = next;
            continue;
        }

        const char *key_end = strstr(cursor + 5, "</key>");
        if (!key_end) break;
        char key[160];
        lockdown_xml_text(cursor + 5, (size_t)(key_end - (cursor + 5)), key, sizeof(key));
        cursor = key_end + strlen("</key>");
        while (*cursor == ' ' || *cursor == '\r' || *cursor == '\n' || *cursor == '\t') cursor++;

        char value[1024] = "";
        const char *value_end = NULL;
        const char *type = NULL;
        if (!strncmp(cursor, "<true/>", 7)) {
            strcpy(value, "true");
            cursor += 7;
            type = "bool";
        } else if (!strncmp(cursor, "<true />", 8)) {
            strcpy(value, "true");
            cursor += 8;
            type = "bool";
        } else if (!strncmp(cursor, "<false/>", 8)) {
            strcpy(value, "false");
            cursor += 8;
            type = "bool";
        } else if (!strncmp(cursor, "<false />", 9)) {
            strcpy(value, "false");
            cursor += 9;
            type = "bool";
        } else if (!strncmp(cursor, "<string>", 8)) {
            const char *start = cursor + 8;
            value_end = strstr(start, "</string>");
            if (!value_end) break;
            lockdown_xml_text(start, (size_t)(value_end - start), value, sizeof(value));
            cursor = value_end + strlen("</string>");
            type = "string";
        } else if (!strncmp(cursor, "<integer>", 9)) {
            const char *start = cursor + 9;
            value_end = strstr(start, "</integer>");
            if (!value_end) break;
            lockdown_xml_text(start, (size_t)(value_end - start), value, sizeof(value));
            cursor = value_end + strlen("</integer>");
            type = "integer";
        } else if (!strncmp(cursor, "<real>", 6)) {
            const char *start = cursor + 6;
            value_end = strstr(start, "</real>");
            if (!value_end) break;
            lockdown_xml_text(start, (size_t)(value_end - start), value, sizeof(value));
            cursor = value_end + strlen("</real>");
            type = "real";
        } else if (!strncmp(cursor, "<date>", 6)) {
            const char *start = cursor + 6;
            value_end = strstr(start, "</date>");
            if (!value_end) break;
            lockdown_xml_text(start, (size_t)(value_end - start), value, sizeof(value));
            cursor = value_end + strlen("</date>");
            type = "date";
        } else if (!strncmp(cursor, "<data>", 6)) {
            const char *start = cursor + 6;
            value_end = strstr(start, "</data>");
            if (!value_end) break;
            snprintf(value, sizeof(value), "[data: %zu base64 chars]",
                     (size_t)(value_end - start));
            cursor = value_end + strlen("</data>");
            type = "data";
        } else if (!strncmp(cursor, "<dict>", 6)) {
            const char *end = lockdown_skip_container(cursor, "dict");
            if (!end) break;
            strcpy(value, "[dictionary]");
            cursor = end;
            type = "dict";
        } else if (!strncmp(cursor, "<array>", 7)) {
            const char *end = lockdown_skip_container(cursor, "array");
            if (!end) break;
            strcpy(value, "[array]");
            cursor = end;
            type = "array";
        } else if (!strncmp(cursor, "<string/>", 9)) {
            strcpy(value, "");
            cursor += 9;
            type = "string";
        } else {
            const char *next = strchr(cursor, '>');
            if (!next) break;
            cursor = next + 1;
            continue;
        }

        if (key[0]) {
            fprintf(stdout, "%s key=%s type=%s value=%s\n", prefix, key, type, value);
            count++;
        }
    }
    return count;
}

/* GetValue without a Key returns the complete dictionary that Lockdown is
 * willing to expose in this session. This is the broadest unpaired query. */
static int lockdown_get_dictionary_values(libusb_device_handle *handle,
                                          uint8_t endpoint_in, uint8_t endpoint_out,
                                          uint16_t *peer_mux_rx_ack, uint16_t source_port,
                                          uint16_t lockdown_port, uint32_t *send_seq,
                                          uint32_t *recv_next, uint16_t *next_packet_id,
                                          const char *domain) {
    char request[1024];
    if (domain && domain[0]) {
        snprintf(request, sizeof(request),
                 "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                 "<plist version=\"1.0\"><dict>"
                 "<key>Label</key><string>DroidTools</string>"
                 "<key>Request</key><string>GetValue</string>"
                 "<key>Domain</key><string>%s</string>"
                 "</dict></plist>", domain);
    } else {
        snprintf(request, sizeof(request),
                 "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                 "<plist version=\"1.0\"><dict>"
                 "<key>Label</key><string>DroidTools</string>"
                 "<key>Request</key><string>GetValue</string>"
                 "</dict></plist>");
    }

    char response[LOCKDOWN_STREAM_CAPACITY + 1];
    const int rc = lockdown_exchange_xml(handle, endpoint_in, endpoint_out,
                                          peer_mux_rx_ack, source_port, lockdown_port,
                                          send_seq, recv_next, next_packet_id,
                                          request, response, sizeof(response));
    char domain_prefix[256];
    const char *prefix = "LOCKDOWN_GETVALUE";
    if (domain && domain[0]) {
        snprintf(domain_prefix, sizeof(domain_prefix),
                 "LOCKDOWN_GETVALUE_DOMAIN domain=%s", domain);
        prefix = domain_prefix;
    }
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_GETVALUE_DICTIONARY_TRANSPORT_ERROR domain=%s code=%d\n",
                (domain && domain[0]) ? domain : "default", rc);
        return rc;
    }

    const int count = lockdown_log_value_dictionary(response, prefix);
    fprintf(stdout, "LOCKDOWN_GETVALUE_DICTIONARY_OK domain=%s count=%d\n",
            (domain && domain[0]) ? domain : "default", count);
    return count > 0 ? 0 : 1;
}

static int lockdown_response_success(const char *xml, const char *expected_verb) {
    if (!xml || !expected_verb) return 0;

    /* Lockdown replies must correspond to the verb we just sent. */
    const char *request_key = strstr(xml, "<key>Request</key>");
    const char *request_value = request_key ? strstr(request_key, "<string>") : NULL;
    if (!request_value) return 0;
    request_value += strlen("<string>");
    const char *request_end = strstr(request_value, "</string>");
    if (!request_end ||
        (size_t)(request_end - request_value) != strlen(expected_verb) ||
        strncmp(request_value, expected_verb, strlen(expected_verb)) != 0) {
        return 0;
    }

    /* Modern Lockdown versions may omit Result entirely. The upstream
       libimobiledevice behavior treats a matching reply without Error as success. */
    if (strstr(xml, "<key>Error</key>")) return 0;

    const char *result_key = strstr(xml, "<key>Result</key>");
    if (!result_key) {
        fprintf(stdout, "LOCKDOWN_%s_RESULT_FIELD_ABSENT_ASSUMED_SUCCESS\n", expected_verb);
        return 1;
    }

    const char *result_value = strstr(result_key, "<string>");
    if (!result_value) return 0;
    result_value += strlen("<string>");
    const char *result_end = strstr(result_value, "</string>");
    if (!result_end) return 0;
    return (size_t)(result_end - result_value) == strlen("Success") &&
           strncmp(result_value, "Success", strlen("Success")) == 0;
}


static int diagnostics_relay_response_success(const char *xml) {
    if (!xml || strstr(xml, "<key>Error</key>")) return 0;
    char result[64] = "";
    if (lockdown_xml_string_value(xml, "Status", result, sizeof(result)) != 0)
        return 0;
    return strcmp(result, "Success") == 0;
}

static void lockdown_log_error(const char *prefix, const char *xml) {
    const char *error_key = strstr(xml, "<key>Error</key>");
    const char *error_value = error_key ? strstr(error_key, "<string>") : NULL;
    if (error_value) {
        error_value += 8;
        const char *end = strstr(error_value, "</string>");
        if (end) {
            fprintf(stdout, "%s error=%.*s\n", prefix, (int)(end - error_value), error_value);
            return;
        }
    }
    fprintf(stdout, "%s response=not-success\n", prefix);
}


/* Open an additional usbmux v2 TCP stream for a Lockdown-started service. */
static int mux_tcp_connect(libusb_device_handle *handle,
                           uint8_t endpoint_in, uint8_t endpoint_out,
                           uint16_t *peer_mux_rx_ack, uint16_t source_port,
                           uint16_t destination_port, uint16_t *next_mux_packet_id,
                           uint32_t *send_seq, uint32_t *recv_next) {
    unsigned char response[RX_CAPACITY];
    int transferred = 0;
    if (!next_mux_packet_id || !peer_mux_rx_ack) return LIBUSB_ERROR_INVALID_PARAM;
    /* This is a second usbmux TCP stream on the same USB mux transport.
       Its SYN must acknowledge the latest device-wide mux TX sequence,
       not reset the mux receive acknowledgement to zero. */
    int rc = send_mux_tcp(handle, endpoint_out, *next_mux_packet_id, *peer_mux_rx_ack,
                          source_port, destination_port, 0, 0, 0x02);
    if (rc != 0) return rc;
    *next_mux_packet_id = (uint16_t)(*next_mux_packet_id + 1U);
    rc = read_mux_tcp_packet(handle, endpoint_in, response, (int)sizeof(response),
                             &transferred, peer_mux_rx_ack, "read diagnostics relay TCP SYN-ACK", 2000U, 16);
    if (rc != 0) return rc;
    if (transferred < 36 || get_be32(response) != 6 ||
        get_be32(response + 8) != 0xfaceface) return LIBUSB_ERROR_IO;
    uint32_t packet_length = get_be32(response + 4);
    uint16_t peer_source = get_be16(response + 16);
    uint16_t peer_destination = get_be16(response + 18);
    uint32_t peer_seq = get_be32(response + 20);
    uint32_t peer_ack = get_be32(response + 24);
    uint8_t tcp_header_length = (uint8_t)((response[28] >> 4) * 4);
    uint8_t flags = response[29];
    if (packet_length < 36 || packet_length > (uint32_t)transferred ||
        tcp_header_length < 20 || peer_source != destination_port ||
        peer_destination != source_port || (flags & 0x04) ||
        (flags & 0x12) != 0x12 || peer_ack != 1) {
        fprintf(stdout,
                "DEVICE_ACTION_SERVICE_TCP_REJECTED sport=%u dport=%u flags=0x%02x ack=%u\n",
                peer_source, peer_destination, flags, peer_ack);
        return LIBUSB_ERROR_PIPE;
    }
    *send_seq = 1;
    *recv_next = peer_seq + 1;
    rc = send_mux_tcp(handle, endpoint_out, *next_mux_packet_id,
                      *peer_mux_rx_ack, source_port, destination_port,
                      *send_seq, *recv_next, 0x10);
    if (rc == 0) {
        *next_mux_packet_id = (uint16_t)(*next_mux_packet_id + 1U);
        fprintf(stdout, "DEVICE_ACTION_SERVICE_TCP_CONNECTED port=%u\n", destination_port);
    }
    return rc;
}

static int perform_lockdown_device_action(
    libusb_device_handle *handle, uint8_t endpoint_in, uint8_t endpoint_out,
    uint16_t *peer_mux_rx_ack, uint16_t lockdown_source_port, uint16_t lockdown_port,
    uint32_t *lockdown_send_seq, uint32_t *lockdown_recv_next,
    uint16_t *next_mux_packet_id, const char *action, const char *tls_credentials_path,
    int lockdown_ssl_required, struct lockdown_tls_session *lockdown_tls) {

    if (!next_mux_packet_id) return LIBUSB_ERROR_INVALID_PARAM;
    char response[8192];

    /* Restart and Shutdown are provided by Apple's diagnostics_relay service,
       not by a Lockdown Request. Start the service, open its usbmux TCP stream,
       then send the documented plist command. */
    if (strcmp(action, "restart") == 0 || strcmp(action, "shutdown") == 0) {
        const char *service_request =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            "<plist version=\"1.0\"><dict>"
            "<key>Label</key><string>DroidTools</string>"
            "<key>Request</key><string>StartService</string>"
            "<key>Service</key><string>com.apple.mobile.diagnostics_relay</string>"
            "</dict></plist>";
        int rc;
        if (lockdown_ssl_required) {
            if (!lockdown_tls) {
                fprintf(stdout, "DEVICE_ACTION_FAILED action=%s reason=LOCKDOWN_TLS_SESSION_MISSING\n", action);
                return -1;
            }
            rc = lockdown_exchange_xml_tls(&lockdown_tls->ssl, service_request,
                                            response, sizeof(response));
            *next_mux_packet_id = lockdown_tls->transport.next_mux_packet_id;
        } else {
            rc = lockdown_exchange_xml(handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
                                       lockdown_source_port, lockdown_port,
                                       lockdown_send_seq, lockdown_recv_next,
                                       next_mux_packet_id, service_request,
                                       response, sizeof(response));
        }
        if (rc != 0) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=start_diagnostics_service_transport code=%d\n",
                    action, rc);
            return rc;
        }
        if (!lockdown_response_success(response, "StartService")) {
            lockdown_log_error("DEVICE_ACTION_DIAGNOSTICS_SERVICE_REJECTED", response);
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=start_diagnostics_service_response\n", action);
            return 1;
        }
        int service_port = 0;
        if (lockdown_xml_integer_value(response, "Port", &service_port) != 0) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s reason=DIAGNOSTICS_SERVICE_PORT_MISSING\n", action);
            return 1;
        }
        int service_ssl = lockdown_xml_boolean_value(response, "EnableServiceSSL") == 1;
        fprintf(stdout, "DEVICE_ACTION_DIAGNOSTICS_SERVICE_STARTED port=%d ssl=%d\n",
                service_port, service_ssl);

        const uint16_t service_source_port = 0xC354;
        uint32_t service_send_seq = 0;
        uint32_t service_recv_next = 0;
        rc = mux_tcp_connect(handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
                             service_source_port, (uint16_t)service_port,
                             next_mux_packet_id, &service_send_seq, &service_recv_next);
        if (rc != 0) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=diagnostics_service_tcp code=%d\n",
                    action, rc);
            return rc;
        }

        char command[512];
        snprintf(command, sizeof(command),
                 "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                 "<plist version=\"1.0\"><dict>"
                 "<key>Request</key><string>%s</string>"
                 "<key>WaitForDisconnect</key><true/>"
                 "</dict></plist>",
                 strcmp(action, "restart") == 0 ? "Restart" : "Shutdown");
        char service_response[8192] = {0};
        if (service_ssl) {
            struct lockdown_tls_session service_tls;
            rc = lockdown_tls_enable(&service_tls, handle, endpoint_in, endpoint_out,
                                     peer_mux_rx_ack, service_source_port,
                                     (uint16_t)service_port, &service_send_seq,
                                     &service_recv_next, *next_mux_packet_id,
                                     tls_credentials_path);
            if (rc == 0) {
                *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
                rc = lockdown_exchange_xml_tls(&service_tls.ssl, command,
                                                service_response, sizeof(service_response));
                *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
                (void)mbedtls_ssl_close_notify(&service_tls.ssl);
            }
            lockdown_tls_session_free(&service_tls);
        } else {
            rc = lockdown_exchange_xml(handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
                                       service_source_port, (uint16_t)service_port,
                                       &service_send_seq, &service_recv_next,
                                       next_mux_packet_id, command,
                                       service_response, sizeof(service_response));
        }
        if (rc != 0) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=diagnostics_service_exchange code=%d\n",
                    action, rc);
            return rc;
        }
        char service_status[64] = {0};
        if (lockdown_xml_string_value(service_response, "Status",
                                      service_status, sizeof(service_status)) != 0 ||
            strcmp(service_status, "Success") != 0) {
            fprintf(stdout, "DEVICE_ACTION_DIAGNOSTICS_RELAY_REJECTED status=%s\n",
                    service_status[0] ? service_status : "missing");
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=diagnostics_relay_response\n", action);
            return 1;
        }
        fprintf(stdout, "DEVICE_ACTION_SUCCESS action=%s\n", action);
        return 0;
    }
    if (strcmp(action, "recovery") == 0) {
        const char *request =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            "<plist version=\"1.0\"><dict>"
            "<key>Label</key><string>DroidTools</string>"
            "<key>Request</key><string>EnterRecovery</string>"
            "</dict></plist>";
        int rc;
        if (lockdown_ssl_required) {
            if (!lockdown_tls) {
                fprintf(stdout, "DEVICE_ACTION_FAILED action=recovery reason=LOCKDOWN_TLS_SESSION_MISSING\n");
                return -1;
            }
            rc = lockdown_exchange_xml_tls(&lockdown_tls->ssl, request,
                                           response, sizeof(response));
            *next_mux_packet_id = lockdown_tls->transport.next_mux_packet_id;
        } else {
            rc = lockdown_exchange_xml(
                handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
                lockdown_source_port, lockdown_port,
                lockdown_send_seq, lockdown_recv_next, next_mux_packet_id,
                request, response, sizeof(response));
        }
        if (rc != 0) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=recovery stage=lockdown_transport code=%d\n", rc);
            return rc;
        }
        if (!lockdown_response_success(response, "EnterRecovery")) {
            lockdown_log_error("DEVICE_ACTION_RECOVERY_REJECTED", response);
            fprintf(stdout, "DEVICE_ACTION_FAILED action=recovery stage=lockdown_response\n");
            return 1;
        }
        fprintf(stdout, "DEVICE_ACTION_SUCCESS action=recovery\n");
        return 0;
    }

    if (strcmp(action, "mobilebackup2_probe") == 0) {
        if (!lockdown_ssl_required || !lockdown_tls) {
            fprintf(stdout, "MOBILEBACKUP2_PROBE_FAILED reason=LOCKDOWN_TLS_SESSION_REQUIRED\n");
            return -1;
        }

        const char *request =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            "<plist version=\"1.0\"><dict>"
            "<key>Label</key><string>DroidTools</string>"
            "<key>Request</key><string>StartService</string>"
            "<key>Service</key><string>com.apple.mobilebackup2</string>"
            "</dict></plist>";

        int rc = lockdown_exchange_xml_tls(
            &lockdown_tls->ssl, request, response, sizeof(response)
        );
        *next_mux_packet_id = lockdown_tls->transport.next_mux_packet_id;
        if (rc != 0) {
            fprintf(stdout, "MOBILEBACKUP2_PROBE_FAILED stage=start_service_transport code=%d\n", rc);
            return rc;
        }

        int service_port = 0;
        if (!lockdown_response_success(response, "StartService") ||
            lockdown_xml_integer_value(response, "Port", &service_port) != 0 ||
            service_port <= 0 || service_port > 65535) {
            lockdown_log_error("MOBILEBACKUP2_START_SERVICE_REJECTED", response);
            fprintf(stdout, "MOBILEBACKUP2_PROBE_FAILED stage=start_service_response\n");
            return 1;
        }
        int service_ssl = lockdown_xml_boolean_value(response, "EnableServiceSSL") == 1;
        fprintf(stdout, "MOBILEBACKUP2_SERVICE_STARTED port=%d ssl=%d\n",
                service_port, service_ssl);

        const uint16_t service_source_port = 0xC352;
        uint32_t service_send_seq = 0;
        uint32_t service_recv_next = 0;
        rc = mux_tcp_connect(
            handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
            service_source_port, (uint16_t)service_port,
            next_mux_packet_id, &service_send_seq, &service_recv_next
        );
        if (rc != 0) {
            fprintf(stdout, "MOBILEBACKUP2_PROBE_FAILED stage=service_tcp code=%d\n", rc);
            return rc;
        }

        unsigned char length_prefix[4];
        uint32_t payload_length = 0;
        unsigned char *payload = NULL;
        if (service_ssl) {
            struct lockdown_tls_session service_tls;
            rc = lockdown_tls_enable(
                &service_tls, handle, endpoint_in, endpoint_out,
                peer_mux_rx_ack, service_source_port, (uint16_t)service_port,
                &service_send_seq, &service_recv_next,
                *next_mux_packet_id, tls_credentials_path
            );
            if (rc == 0) {
                *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
                rc = lockdown_tls_read_exact(&service_tls.ssl, length_prefix,
                                             sizeof(length_prefix));
            }
            if (rc == 0) {
                payload_length = get_be32(length_prefix);
                if (payload_length < 8 || payload_length > 16U * 1024U * 1024U) {
                    rc = MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
                } else {
                    payload = (unsigned char *)malloc(payload_length);
                    if (!payload) rc = MBEDTLS_ERR_SSL_ALLOC_FAILED;
                }
            }
            if (rc == 0) {
                rc = lockdown_tls_read_exact(&service_tls.ssl, payload, payload_length);
            }
            *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
            if (rc == 0) (void)mbedtls_ssl_close_notify(&service_tls.ssl);
            lockdown_tls_session_free(&service_tls);
        } else {
            struct lockdown_tls_transport service_transport;
            memset(&service_transport, 0, sizeof(service_transport));
            service_transport.handle = handle;
            service_transport.endpoint_in = endpoint_in;
            service_transport.endpoint_out = endpoint_out;
            service_transport.peer_mux_rx_ack = peer_mux_rx_ack;
            service_transport.source_port = service_source_port;
            service_transport.lockdown_port = (uint16_t)service_port;
            service_transport.send_seq = &service_send_seq;
            service_transport.recv_next = &service_recv_next;
            service_transport.next_mux_packet_id = *next_mux_packet_id;

            rc = lockdown_mux_read_exact(&service_transport, length_prefix,
                                         sizeof(length_prefix));
            if (rc == 0) {
                payload_length = get_be32(length_prefix);
                if (payload_length < 8 || payload_length > 16U * 1024U * 1024U) {
                    rc = MBEDTLS_ERR_SSL_BAD_INPUT_DATA;
                } else {
                    payload = (unsigned char *)malloc(payload_length);
                    if (!payload) rc = MBEDTLS_ERR_SSL_ALLOC_FAILED;
                }
            }
            if (rc == 0) {
                rc = lockdown_mux_read_exact(&service_transport, payload, payload_length);
            }
            *next_mux_packet_id = service_transport.next_mux_packet_id;
        }

        if (rc != 0) {
            free(payload);
            fprintf(stdout, "MOBILEBACKUP2_PROBE_FAILED stage=first_device_link_frame code=%d\n", rc);
            return rc;
        }

        const int is_binary_plist = payload_length >= 8 &&
            memcmp(payload, "bplist00", 8) == 0;
        const int is_version_exchange = lockdown_bytes_contain(
            payload, payload_length, "DLMessageVersionExchange"
        );
        if (!is_binary_plist || !is_version_exchange) {
            fprintf(stdout,
                    "MOBILEBACKUP2_PROBE_FAILED stage=first_device_link_frame invalid=1 bytes=%u binary_plist=%d version_exchange=%d\n",
                    payload_length, is_binary_plist, is_version_exchange);
            free(payload);
            return 1;
        }

        fprintf(stdout,
                "MOBILEBACKUP2_DEVICE_LINK_FRAME_OK type=DLMessageVersionExchange bytes=%u binary_plist=1\n",
                payload_length);
        fprintf(stdout,
                "MOBILEBACKUP2_PROBE_SUCCESS restore_sent=0 device_modified=0 reboot_requested=0\n");
        free(payload);
        return 0;
    }

    if (strcmp(action, "mobilebackup2_proxy") == 0) {
        if (!lockdown_ssl_required || !lockdown_tls) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED reason=LOCKDOWN_TLS_SESSION_REQUIRED\n");
            return -1;
        }
        const char *request =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            "<plist version=\"1.0\"><dict>"
            "<key>Label</key><string>DroidTools</string>"
            "<key>Request</key><string>StartService</string>"
            "<key>Service</key><string>com.apple.mobilebackup2</string>"
            "</dict></plist>";
        int rc = lockdown_exchange_xml_tls(&lockdown_tls->ssl, request, response, sizeof(response));
        *next_mux_packet_id = lockdown_tls->transport.next_mux_packet_id;
        if (rc != 0) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=start_service_transport code=%d\n", rc);
            return rc;
        }
        int service_port = 0;
        if (!lockdown_response_success(response, "StartService") ||
            lockdown_xml_integer_value(response, "Port", &service_port) != 0 ||
            service_port <= 0 || service_port > 65535) {
            lockdown_log_error("MOBILEBACKUP2_PROXY_START_SERVICE_REJECTED", response);
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=start_service_response\n");
            return 1;
        }
        int service_ssl = lockdown_xml_boolean_value(response, "EnableServiceSSL") == 1;
        if (!service_ssl) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED reason=SERVICE_TLS_NOT_ENABLED\n");
            return 1;
        }
        fprintf(stderr, "MOBILEBACKUP2_PROXY_SERVICE_STARTED port=%d ssl=1\n", service_port);
        const uint16_t service_source_port = 0xC353;
        uint32_t service_send_seq = 0;
        uint32_t service_recv_next = 0;
        rc = mux_tcp_connect(handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
                             service_source_port, (uint16_t)service_port,
                             next_mux_packet_id, &service_send_seq, &service_recv_next);
        if (rc != 0) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=service_tcp code=%d\n", rc);
            return rc;
        }
        struct lockdown_tls_session service_tls;
        memset(&service_tls, 0, sizeof(service_tls));
        rc = lockdown_tls_enable(&service_tls, handle, endpoint_in, endpoint_out,
                                 peer_mux_rx_ack, service_source_port, (uint16_t)service_port,
                                 &service_send_seq, &service_recv_next,
                                 *next_mux_packet_id, tls_credentials_path);
        if (rc != 0) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED stage=service_tls code=%d\n", rc);
            lockdown_tls_session_free(&service_tls);
            return rc;
        }
        *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
        rc = mobilebackup2_proxy_stream(&service_tls);
        *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
        (void)mbedtls_ssl_close_notify(&service_tls.ssl);
        lockdown_tls_session_free(&service_tls);
        if (rc == 0)
            fprintf(stderr, "MOBILEBACKUP2_PROXY_CLOSED restore_sent=0 device_modified=0 reboot_requested=0\n");
        return rc;
    }

    if (strcmp(action, "restart") != 0 && strcmp(action, "shutdown") != 0) {
        fprintf(stdout, "DEVICE_ACTION_FAILED action=unknown\n");
        return LIBUSB_ERROR_INVALID_PARAM;
    }

    const char *service_names[] = {
        "com.apple.mobile.diagnostics_relay",
        "com.apple.iosdiagnostics.relay"
    };
    int service_port = 0;
    int service_ssl = 0;
    int started = 0;
    for (size_t i = 0; i < sizeof(service_names) / sizeof(service_names[0]); ++i) {
        char start_request[1024];
        snprintf(start_request, sizeof(start_request),
                 "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                 "<plist version=\"1.0\"><dict>"
                 "<key>Label</key><string>DroidTools</string>"
                 "<key>Request</key><string>StartService</string>"
                 "<key>Service</key><string>%s</string>"
                 "</dict></plist>", service_names[i]);
        int rc;
        if (lockdown_ssl_required) {
            if (!lockdown_tls) {
                fprintf(stdout, "DEVICE_ACTION_FAILED action=%s reason=LOCKDOWN_TLS_SESSION_MISSING\n", action);
                return -1;
            }
            rc = lockdown_exchange_xml_tls(&lockdown_tls->ssl, start_request,
                                           response, sizeof(response));
            *next_mux_packet_id = lockdown_tls->transport.next_mux_packet_id;
        } else {
            rc = lockdown_exchange_xml(
                handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
                lockdown_source_port, lockdown_port,
                lockdown_send_seq, lockdown_recv_next, next_mux_packet_id,
                start_request, response, sizeof(response));
        }
        if (rc != 0) {
            fprintf(stdout, "DEVICE_ACTION_START_SERVICE_TRANSPORT_ERROR code=%d\n", rc);
            return rc;
        }
        if (strstr(response, "<key>Error</key>")) {
            lockdown_log_error("DEVICE_ACTION_START_SERVICE_REJECTED", response);
            continue;
        }
        if (!lockdown_response_success(response, "StartService") ||
            lockdown_xml_integer_value(response, "Port", &service_port) != 0) {
            fprintf(stdout, "DEVICE_ACTION_START_SERVICE_BAD_RESPONSE service=%s\n", service_names[i]);
            continue;
        }
        service_ssl = lockdown_xml_boolean_value(response, "EnableServiceSSL") == 1;
        started = 1;
        fprintf(stdout, "DEVICE_ACTION_DIAGNOSTICS_SERVICE_READY port=%d ssl=%d\n",
                service_port, service_ssl);
        break;
    }
    if (!started) {
        fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=start_diagnostics_service\n", action);
        return 1;
    }

    const uint16_t service_source_port = 0xC351;
    uint32_t service_send_seq = 0;
    uint32_t service_recv_next = 0;
    int rc = mux_tcp_connect(
        handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
        service_source_port, (uint16_t)service_port,
        next_mux_packet_id, &service_send_seq, &service_recv_next);
    if (rc != 0) {
        fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=service_tcp code=%d\n", action, rc);
        return rc;
    }

    char action_request[512];
    snprintf(action_request, sizeof(action_request),
             "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
             "<plist version=\"1.0\"><dict>"
             "<key>Request</key><string>%s</string>"
             "<key>WaitForDisconnect</key><true/>"
             "</dict></plist>", action[0] == 'r' ? "Restart" : "Shutdown");

    const char *goodbye_request =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Request</key><string>Goodbye</string>"
        "</dict></plist>";

    if (service_ssl) {
        struct lockdown_tls_session service_tls;
        rc = lockdown_tls_enable(
            &service_tls, handle, endpoint_in, endpoint_out,
            peer_mux_rx_ack, service_source_port, (uint16_t)service_port,
            &service_send_seq, &service_recv_next,
            *next_mux_packet_id, tls_credentials_path);
        if (rc == 0) {
            *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
            rc = lockdown_exchange_xml_tls(&service_tls.ssl, action_request,
                                           response, sizeof(response));
            *next_mux_packet_id = service_tls.transport.next_mux_packet_id;
            if (rc == 0) {
                if (diagnostics_relay_response_success(response)) {
                    fprintf(stdout, "DEVICE_ACTION_SUCCESS action=%s transport=tls\n", action);
                    rc = 0;
                } else {
                    char result_value[64] = "";
                    (void)lockdown_xml_string_value(response, "Status", result_value, sizeof(result_value));
                    lockdown_log_error("DEVICE_ACTION_DIAGNOSTICS_RELAY_REJECTED", response);
                    fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=service_reply result=%s\n",
                            action, result_value[0] ? result_value : "missing");
                    rc = 1;
                }
            } else {
                fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=service_tls_exchange code=%d\n",
                        action, rc);
            }
            if (rc == 0 && diagnostics_relay_response_success(response)) {
                int goodbye_rc = lockdown_exchange_xml_tls(
                    &service_tls.ssl, goodbye_request, response, sizeof(response));
                if (goodbye_rc == 0 && diagnostics_relay_response_success(response)) {
                    fprintf(stdout, "DEVICE_ACTION_GOODBYE_OK transport=tls\n");
                } else {
                    fprintf(stdout, "DEVICE_ACTION_GOODBYE_FAILED transport=tls code=%d\n",
                            goodbye_rc);
                }
            }
            (void)mbedtls_ssl_close_notify(&service_tls.ssl);
        }
        lockdown_tls_session_free(&service_tls);
        return rc;
    }

    rc = lockdown_exchange_xml(
        handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
        service_source_port, (uint16_t)service_port,
        &service_send_seq, &service_recv_next,
        next_mux_packet_id, action_request, response, sizeof(response));
    if (rc != 0) {
        fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=service_exchange code=%d\n",
                action, rc);
        return rc;
    }
    if (diagnostics_relay_response_success(response)) {
        int goodbye_rc = lockdown_exchange_xml(
            handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
            service_source_port, (uint16_t)service_port,
            &service_send_seq, &service_recv_next,
            next_mux_packet_id, goodbye_request, response, sizeof(response));
        if (goodbye_rc == 0) {
            if (diagnostics_relay_response_success(response)) {
                fprintf(stdout, "DEVICE_ACTION_GOODBYE_OK transport=plain\n");
            } else {
                fprintf(stdout, "DEVICE_ACTION_GOODBYE_FAILED transport=plain response_not_success\n");
            }
        } else {
            fprintf(stdout, "DEVICE_ACTION_GOODBYE_FAILED transport=plain code=%d\n", goodbye_rc);
        }
        fprintf(stdout, "DEVICE_ACTION_SUCCESS action=%s transport=plain\n", action);
        return 0;
    }
    char service_result[64] = "";
    (void)lockdown_xml_string_value(response, "Status", service_result, sizeof(service_result));
    lockdown_log_error("DEVICE_ACTION_DIAGNOSTICS_RELAY_REJECTED", response);
    fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=service_reply result=%s\n",
            action, service_result[0] ? service_result : "missing");
    return 1;
}


static int lockdown_send_pair_verb(libusb_device_handle *handle,
                                   uint8_t endpoint_in, uint8_t endpoint_out,
                                   uint16_t *peer_mux_rx_ack, uint16_t source_port,
                                   uint16_t lockdown_port, uint32_t *send_seq,
                                   uint32_t *recv_next, uint16_t *next_packet_id,
                                   const char *pair_record_dict,
                                   const char *verb) {
    const char *prefix =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>";
    const char *middle =
        "</string><key>ProtocolVersion</key><string>2</string>"
        "<key>PairRecord</key>";
    const char *suffix =
        "<key>PairingOptions</key><dict>"
        "<key>ExtendedPairingErrors</key><true/>"
        "</dict></dict></plist>";
    size_t request_length = strlen(prefix) + strlen(verb) + strlen(middle) +
                            strlen(pair_record_dict) + strlen(suffix);
    char *request = (char *)malloc(request_length + 1);
    if (!request) return LIBUSB_ERROR_NO_MEM;
    snprintf(request, request_length + 1, "%s%s%s%s%s",
             prefix, verb, middle, pair_record_dict, suffix);

    char response[32768];
    int rc = lockdown_exchange_xml(handle, endpoint_in, endpoint_out,
                                   peer_mux_rx_ack, source_port, lockdown_port,
                                   send_seq, recv_next, next_packet_id,
                                   request, response, sizeof(response));
    free(request);
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_%s_TRANSPORT_ERROR=%d\n", verb, rc);
        return rc;
    }

    char error[128] = "";
    if (lockdown_xml_string_value(response, "Error", error, sizeof(error)) == 0) {
        if (strcmp(error, "PairingDialogResponsePending") == 0) {
            fprintf(stdout, "LOCKDOWN_%s_DIALOG_PENDING\n", verb);
            return 2;
        }
        if (strcmp(error, "UserDeniedPairing") == 0) {
            fprintf(stdout, "LOCKDOWN_%s_USER_DENIED\n", verb);
            return 3;
        }
        if (strcmp(error, "PasswordProtected") == 0) {
            fprintf(stdout, "LOCKDOWN_%s_PASSWORD_PROTECTED\n", verb);
            return 4;
        }
        fprintf(stdout, "LOCKDOWN_%s_REJECTED error=%s\n", verb, error);
        return 1;
    }

    if (lockdown_response_success(response, verb)) {
        fprintf(stdout, "LOCKDOWN_%s_OK\n", verb);
        return 0;
    }
    lockdown_log_error(verb[0] == 'P' && verb[1] == 'a' ? "LOCKDOWN_PAIR" :
                       "LOCKDOWN_VALIDATEPAIR", response);
    return 1;
}

static int lockdown_pair_with_record(libusb_device_handle *handle,
                                     uint8_t endpoint_in, uint8_t endpoint_out,
                                     uint16_t *peer_mux_rx_ack, uint16_t source_port,
                                     uint16_t lockdown_port, uint32_t *send_seq,
                                     uint32_t *recv_next, uint16_t *next_packet_id,
                                     const char *pair_record_dict, int *ssl_enabled) {
    /*
     * Modern iOS removed ValidatePair from the normal handshake (iOS 11+).
     * Try StartSession with the saved PairRecord first. Only an explicit
     * InvalidHostID response justifies starting a new Pair request.
     */
    if (!next_packet_id) return LIBUSB_ERROR_INVALID_PARAM;

    int rc = lockdown_start_session(
        handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
        source_port, lockdown_port, send_seq, recv_next,
        next_packet_id, pair_record_dict, ssl_enabled
    );

    if (rc == 0) {
        fprintf(stdout, "LOCKDOWN_PAIRING_ALREADY_VALID source=StartSession\n");
        return 0;
    }
    if (rc < 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_ABORTED_TRANSPORT rc=%d\n", rc);
        return rc;
    }
    if (rc != 2) {
        fprintf(stdout, "LOCKDOWN_AUTHENTICATION_FAILED_NO_PAIR_FALLBACK rc=%d\n", rc);
        return rc;
    }

    fprintf(stdout, "LOCKDOWN_START_SESSION_REQUIRES_PAIR reason=InvalidHostID\n");
    const unsigned int max_pair_wait_seconds = 90;
    for (unsigned int attempt = 0; attempt < max_pair_wait_seconds; ++attempt) {
        rc = lockdown_send_pair_verb(
            handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
            source_port, lockdown_port, send_seq, recv_next,
            next_packet_id, pair_record_dict, "Pair"
        );

        if (rc == 0) {
            fprintf(stdout, "LOCKDOWN_PAIRING_TRUSTED attempts=%u\n", attempt + 1U);
            break;
        }
        if (rc == 2) {
            if (attempt == 0) {
                fprintf(stdout,
                        "LOCKDOWN_PAIR_WAITING_FOR_USER timeout_seconds=%u action=accept_trust_prompt_on_Apple_device\n",
                        max_pair_wait_seconds);
            }
            if (attempt + 1U < max_pair_wait_seconds) {
                sleep(1);
                continue;
            }
            fprintf(stdout, "LOCKDOWN_PAIR_WAIT_TIMEOUT seconds=%u\n",
                    max_pair_wait_seconds);
            return 1;
        }
        if (rc == 3) {
            fprintf(stdout, "LOCKDOWN_PAIR_USER_DENIED\n");
            return 1;
        }
        if (rc == 4) {
            fprintf(stdout, "LOCKDOWN_PAIR_PASSWORD_PROTECTED\n");
            return 1;
        }
        if (rc < 0) {
            fprintf(stdout, "LOCKDOWN_PAIR_ABORTED_TRANSPORT rc=%d attempt=%u\n",
                    rc, attempt + 1U);
            return rc;
        }
        fprintf(stdout, "LOCKDOWN_PAIR_REJECTED attempt=%u\n", attempt + 1U);
        return 1;
    }

    /* Pair was accepted (or the existing trusted host was refreshed). Open
       the authenticated session before any protected-information requests. */
    rc = lockdown_start_session(
        handle, endpoint_in, endpoint_out, peer_mux_rx_ack,
        source_port, lockdown_port, send_seq, recv_next,
        next_packet_id, pair_record_dict, ssl_enabled
    );
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_AFTER_PAIR_FAILED rc=%d\n", rc);
    }
    return rc;
}

static char *read_pair_record_dict(const char *path) {
    if (!path || !*path) return NULL;
    FILE *file = fopen(path, "rb");
    if (!file) return NULL;
    if (fseek(file, 0, SEEK_END) != 0) { fclose(file); return NULL; }
    long length = ftell(file);
    if (length <= 0 || length > 24000) { fclose(file); return NULL; }
    rewind(file);
    char *content = (char *)malloc((size_t)length + 1);
    if (!content) { fclose(file); return NULL; }
    size_t got = fread(content, 1, (size_t)length, file);
    fclose(file);
    if (got != (size_t)length) { free(content); return NULL; }
    content[got] = '\0';
    if (!strstr(content, "<dict>") || !strstr(content, "</dict>")) {
        free(content);
        return NULL;
    }
    return content;
}

/* Exchange a first Lockdown plist request over the usbmux TCP stream.
 * This deliberately stops before Pair/ValidatePair and TLS. */
static int probe_lockdown_tcp(libusb_device_handle *handle,
                              uint8_t endpoint_in, uint8_t endpoint_out,
                              const char *pair_record_path,
                              const char *tls_credentials_path,
                              const char *device_action) {
    lockdown_last_peer_tcp_ack = 0;
    lockdown_last_peer_tcp_window = 0;
    lockdown_last_peer_tcp_window_raw = 0;
    lockdown_last_peer_tcp_flow_valid = 0;
    const uint16_t source_port = 0xC350;
    const uint16_t lockdown_port = 62078;
    unsigned char response[4096];
    int transferred = 0;
    uint16_t peer_mux_rx_ack = UINT16_MAX;
    int rc = send_mux_tcp(handle, endpoint_out, 1, UINT16_MAX,
                          source_port, lockdown_port, 0, 0, 0x02);
    if (rc != 0) {
        print_libusb_error("send Lockdown TCP SYN", rc);
        return -1;
    }
    rc = read_mux_tcp_packet(handle, endpoint_in, response,
                                  (int)sizeof(response), &transferred, &peer_mux_rx_ack,
                                  "read Lockdown TCP SYN-ACK", 2000U, 16);
    if (rc != 0) return -2;
    if (transferred < 36) {
        fprintf(stderr, "LOCKDOWN_TCP_SHORT_PACKET bytes=%d\n", transferred);
        return -3;
    }
    uint32_t protocol = get_be32(response);
    uint32_t packet_length = get_be32(response + 4);
    uint32_t magic = get_be32(response + 8);
    uint16_t peer_source = get_be16(response + 16);
    uint16_t peer_destination = get_be16(response + 18);
    uint32_t peer_seq = get_be32(response + 20);
    uint32_t peer_ack = get_be32(response + 24);
    uint8_t tcp_header_length = (uint8_t)((response[28] >> 4) * 4);
    uint8_t flags = response[29];
    if (protocol != 6 || magic != 0xfaceface ||
        packet_length < 36 || packet_length > (uint32_t)transferred ||
        tcp_header_length < 20 || peer_source != lockdown_port ||
        peer_destination != source_port) {
        fprintf(stderr, "LOCKDOWN_TCP_BAD_PACKET protocol=%u magic=0x%08x length=%u bytes=%d sport=%u dport=%u\n",
                protocol, magic, packet_length, transferred,
                peer_source, peer_destination);
        return -4;
    }
    if ((flags & 0x04) != 0) {
        fprintf(stdout, "LOCKDOWN_TCP_REFUSED port=%u\n", lockdown_port);
        return 1;
    }
    if ((flags & 0x12) != 0x12 || peer_ack != 1) {
        fprintf(stdout, "LOCKDOWN_TCP_UNEXPECTED flags=0x%02x ack=%u\n", flags, peer_ack);
        return 2;
    }

    uint32_t send_seq = 1;
    uint32_t recv_next = peer_seq + 1;
    rc = send_mux_tcp(handle, endpoint_out, 2, peer_mux_rx_ack,
                      source_port, lockdown_port, send_seq, recv_next, 0x10);
    if (rc != 0) {
        print_libusb_error("send Lockdown TCP ACK", rc);
        return -5;
    }
    fprintf(stdout, "LOCKDOWN_TCP_CONNECTED port=%u peer_seq=%u\n",
            lockdown_port, peer_seq);
    uint16_t next_lockdown_packet_id = 3;

    const char *plist =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>QueryType</string>"
        "</dict></plist>";
    const uint32_t plist_length = (uint32_t)strlen(plist);
    unsigned char request[1024];
    if (plist_length + 4 > sizeof(request)) return -6;
    put_be32(request, plist_length);
    memcpy(request + 4, plist, plist_length);

    unsigned char packet[1200];
    const uint32_t tcp_payload_length = plist_length + 4;
    const uint32_t mux_packet_length = 36 + tcp_payload_length;
    memset(packet, 0, mux_packet_length);
    put_be32(packet, 6);
    put_be32(packet + 4, mux_packet_length);
    put_be32(packet + 8, 0xfeedface);
    put_be16(packet + 12, next_lockdown_packet_id);
    put_be16(packet + 14, peer_mux_rx_ack);
    put_be16(packet + 16, source_port);
    put_be16(packet + 18, lockdown_port);
    put_be32(packet + 20, send_seq);
    put_be32(packet + 24, recv_next);
    packet[28] = 0x50;
    packet[29] = 0x10; /* usbmux data frames use ACK only; PSH is not part of the usbmux TCP dialect */
    put_be16(packet + 30, 0x0200);
    memcpy(packet + 36, request, tcp_payload_length);
    rc = send_packet(handle, endpoint_out, packet, (int)mux_packet_length);
    if (rc != 0) {
        print_libusb_error("send Lockdown QueryType plist", rc);
        return -7;
    }
    next_lockdown_packet_id++;
    send_seq += tcp_payload_length;
    fprintf(stdout, "LOCKDOWN_QUERYTYPE_SENT bytes=%u\n", plist_length);

    unsigned char stream[8192];
    size_t stream_length = 0;
    uint32_t expected_length = 0;
    for (int attempt = 0; attempt < 8; ++attempt) {
        transferred = 0;
        rc = read_mux_tcp_packet(handle, endpoint_in, response,
                                  (int)sizeof(response), &transferred, &peer_mux_rx_ack,
                                  "read Lockdown QueryType response", 2000U, 16);
        if (rc != 0) return -8;
        if (transferred < 36 || get_be32(response) != 6 ||
            get_be32(response + 8) != 0xfaceface) {
            fprintf(stderr, "LOCKDOWN_RESPONSE_BAD_FRAME bytes=%d\n", transferred);
            return -9;
        }
        packet_length = get_be32(response + 4);
        tcp_header_length = (uint8_t)((response[28] >> 4) * 4);
        if (packet_length < (uint32_t)(16 + tcp_header_length) ||
            packet_length > (uint32_t)transferred || tcp_header_length < 20) {
            fprintf(stderr, "LOCKDOWN_RESPONSE_BAD_LENGTH packet=%u received=%d tcp_header=%u\n",
                    packet_length, transferred, tcp_header_length);
            return -10;
        }
            peer_seq = get_be32(response + 20);
        flags = response[29];
        size_t payload_offset = 16 + tcp_header_length;
        size_t payload_length = packet_length - payload_offset;
        if (flags & 0x04) {
            fprintf(stdout, "LOCKDOWN_TCP_RESET_BY_DEVICE\n");
            return -11;
        }
        if (payload_length > 0) {
            if (peer_seq != recv_next) {
                fprintf(stdout, "LOCKDOWN_TCP_OUT_OF_ORDER expected=%u received=%u\n",
                        recv_next, peer_seq);
                return -12;
            }
            if (stream_length + payload_length > sizeof(stream)) return -13;
            memcpy(stream + stream_length, response + payload_offset, payload_length);
            stream_length += payload_length;
            recv_next += (uint32_t)payload_length;
            rc = send_mux_tcp(handle, endpoint_out, next_lockdown_packet_id, peer_mux_rx_ack,
                              source_port, lockdown_port, send_seq, recv_next, 0x10);
            if (rc != 0) {
                print_libusb_error("ACK Lockdown response", rc);
                return -14;
            }
            next_lockdown_packet_id++;
            if (stream_length >= 4 && expected_length == 0) {
                expected_length = get_be32(stream);
                if (expected_length == 0 || expected_length > sizeof(stream) - 5) {
                    fprintf(stderr, "LOCKDOWN_BAD_PLIST_LENGTH=%u\n", expected_length);
                    return -15;
                }
            }
            if (expected_length > 0 && stream_length >= (size_t)expected_length + 4) break;
        } else if ((flags & 0x01) != 0) {
            recv_next += 1;
            rc = send_mux_tcp(handle, endpoint_out, next_lockdown_packet_id, peer_mux_rx_ack,
                              source_port, lockdown_port, send_seq, recv_next, 0x10);
            if (rc == 0) next_lockdown_packet_id++;
            return -16;
        }
    }
    if (expected_length == 0 || stream_length < (size_t)expected_length + 4) {
        fprintf(stderr, "LOCKDOWN_QUERYTYPE_NO_COMPLETE_PLIST received=%zu expected=%u\n",
                stream_length, expected_length);
        return -17;
    }
    stream[4 + expected_length] = 0;
    fprintf(stdout, "LOCKDOWN_QUERYTYPE_REPLY bytes=%u\n", expected_length);
    fprintf(stdout, "LOCKDOWN_PLIST=%s\n", (char *)(stream + 4));

    /* Basic identity must be collected before DevicePublicKey and pairing.
       This makes model/OS visible even if later key or TLS steps fail. */
    const char *basic_identity_keys[] = {
        "ProductType", "ProductVersion", "DeviceName",
        "DeviceClass", "BuildVersion", "HardwareModel"
    };
    for (size_t i = 0; i < sizeof(basic_identity_keys) / sizeof(basic_identity_keys[0]); ++i) {
        int basic_rc = lockdown_get_value(
            handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
            source_port, lockdown_port, &send_seq, &recv_next,
            &next_lockdown_packet_id, basic_identity_keys[i]
        );
        fprintf(stdout, "LOCKDOWN_BASIC_IDENTITY_RESULT key=%s rc=%d\n",
                basic_identity_keys[i], basic_rc);
    }

    /* Fetch the device public key. Pairing certificates must be bound to this key. */
    const char *get_key_plist =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>GetValue</string>"
        "<key>Key</key><string>DevicePublicKey</string>"
        "</dict></plist>";
    const uint32_t get_key_length = (uint32_t)strlen(get_key_plist);
    unsigned char key_request[1024];
    if (get_key_length + 4 > sizeof(key_request)) return -18;
    put_be32(key_request, get_key_length);
    memcpy(key_request + 4, get_key_plist, get_key_length);
    const uint32_t key_key_payload_length_received = get_key_length + 4;
    const uint32_t key_mux_length = 36 + key_key_payload_length_received;
    unsigned char key_packet[1200];
    memset(key_packet, 0, key_mux_length);
    put_be32(key_packet, 6);
    put_be32(key_packet + 4, key_mux_length);
    put_be32(key_packet + 8, 0xfeedface);
    put_be16(key_packet + 12, next_lockdown_packet_id);
    put_be16(key_packet + 14, peer_mux_rx_ack);
    put_be16(key_packet + 16, source_port);
    put_be16(key_packet + 18, lockdown_port);
    put_be32(key_packet + 20, send_seq);
    put_be32(key_packet + 24, recv_next);
    key_packet[28] = 0x50;
    key_packet[29] = 0x10;
    put_be16(key_packet + 30, 0x0200);
    memcpy(key_packet + 36, key_request, key_key_payload_length_received);
    rc = send_packet(handle, endpoint_out, key_packet, (int)key_mux_length);
    if (rc != 0) {
        print_libusb_error("send Lockdown GetValue DevicePublicKey", rc);
        return -19;
    }
    next_lockdown_packet_id++;
    send_seq += key_key_payload_length_received;
    fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_REQUEST_SENT bytes=%u\n", get_key_length);

    unsigned char key_stream[8192];
    size_t key_stream_length = 0;
    uint32_t key_expected_length = 0;
    int key_reply_complete = 0;
    for (int attempt = 0; attempt < 8; ++attempt) {
        transferred = 0;
        rc = read_mux_tcp_packet(handle, endpoint_in, response,
                                  (int)sizeof(response), &transferred, &peer_mux_rx_ack,
                                  "read Lockdown DevicePublicKey response", 2000U, 16);
        if (rc != 0) return -20;
        if (transferred < 36 || get_be32(response) != 6 ||
            get_be32(response + 8) != 0xfaceface) {
            fprintf(stderr, "LOCKDOWN_DEVICE_PUBLIC_KEY_BAD_FRAME bytes=%d\n", transferred);
            return -21;
        }
        packet_length = get_be32(response + 4);
        tcp_header_length = (uint8_t)((response[28] >> 4) * 4);
        if (packet_length < (uint32_t)(16 + tcp_header_length) ||
            packet_length > (uint32_t)transferred || tcp_header_length < 20) {
            fprintf(stderr, "LOCKDOWN_DEVICE_PUBLIC_KEY_BAD_LENGTH packet=%u received=%d\n",
                    packet_length, transferred);
            return -22;
        }
            peer_seq = get_be32(response + 20);
        flags = response[29];
        size_t key_payload_offset = 16 + tcp_header_length;
        size_t key_payload_length_received = packet_length - key_payload_offset;
        if (flags & 0x04) {
            fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_RESET_BY_DEVICE\n");
            return -23;
        }
        if (key_payload_length_received > 0) {
            if (peer_seq != recv_next) {
                fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_OUT_OF_ORDER expected=%u received=%u\n",
                        recv_next, peer_seq);
                return -24;
            }
            if (key_stream_length + key_payload_length_received > sizeof(key_stream)) return -25;
            memcpy(key_stream + key_stream_length, response + key_payload_offset, key_payload_length_received);
            key_stream_length += key_payload_length_received;
            recv_next += (uint32_t)key_payload_length_received;
            rc = send_mux_tcp(handle, endpoint_out, next_lockdown_packet_id, peer_mux_rx_ack,
                              source_port, lockdown_port, send_seq, recv_next, 0x10);
            if (rc != 0) {
                print_libusb_error("ACK Lockdown DevicePublicKey response", rc);
                return -26;
            }
            next_lockdown_packet_id++;
            if (key_stream_length >= 4 && key_expected_length == 0) {
                key_expected_length = get_be32(key_stream);
                if (key_expected_length == 0 || key_expected_length > sizeof(key_stream) - 5) {
                    fprintf(stderr, "LOCKDOWN_DEVICE_PUBLIC_KEY_BAD_PLIST_LENGTH=%u\n", key_expected_length);
                    return -27;
                }
            }
            if (key_expected_length > 0 &&
                key_stream_length >= (size_t)key_expected_length + 4) {
                key_reply_complete = 1;
                break;
            }
        }
    }
    if (!key_reply_complete) {
        fprintf(stderr, "LOCKDOWN_DEVICE_PUBLIC_KEY_NO_COMPLETE_PLIST received=%zu expected=%u\n",
                key_stream_length, key_expected_length);
        return -28;
    }
    key_stream[4 + key_expected_length] = 0;
    const char *key_xml = (const char *)(key_stream + 4);
    const char *key_tag = strstr(key_xml, "<key>Value</key>");
    const char *data_start = key_tag ? strstr(key_tag, "<data>") : NULL;
    const char *data_end = data_start ? strstr(data_start + 6, "</data>") : NULL;
    if (!data_start || !data_end || data_end <= data_start + 6) {
        fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_MISSING_OR_NOT_DATA\n");
        fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_PLIST=%s\n", key_xml);
        return -29;
    }
    size_t public_key_base64_length = (size_t)(data_end - (data_start + 6));
    fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_FOUND base64_chars=%zu\n",
            public_key_base64_length);
    fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_BASE64=");
    for (size_t i = 0; i < public_key_base64_length; ++i) {
        unsigned char ch = (unsigned char)data_start[6 + i];
        if (!isspace(ch)) fputc(ch, stdout);
    }
    fputc('\n', stdout);
    fprintf(stdout, "LOCKDOWN_DEVICE_PUBLIC_KEY_PLIST_VALID\n");

    if (device_action && strcmp(device_action, "prepare") == 0) {
        /* UDID is readable before pairing on supported iOS builds. Keep it
           out of the visible log and expose it only through a private bridge
           line which the Android caller strips before rendering diagnostics. */
        int private_udid_rc = lockdown_get_value(
            handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
            source_port, lockdown_port, &send_seq, &recv_next,
            &next_lockdown_packet_id, "UniqueDeviceID"
        );
        fprintf(stdout, "DROIDTOOLS_PRIVATE_UDID_STATUS=%s\n",
                private_udid_rc == 0 ? "available" : "unavailable");
        fprintf(stdout, "DEVICE_ACTION_PAIR_RECORD_PREPARATION_READY\n");
        return 0;
    }
    if (device_action && device_action[0]) {
        if (!pair_record_path || !pair_record_path[0]) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s reason=PAIR_RECORD_REQUIRED\n", device_action);
            return -30;
        }
        char *action_pair_record = read_pair_record_dict(pair_record_path);
        if (!action_pair_record) {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s reason=PAIR_RECORD_INVALID\n", device_action);
            return -31;
        }
        uint16_t next_action_mux_packet_id = next_lockdown_packet_id;
        int session_ssl_required = 0;
        int pair_rc = lockdown_pair_with_record(
            handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
            source_port, lockdown_port, &send_seq, &recv_next,
            &next_action_mux_packet_id, action_pair_record, &session_ssl_required
        );
        fprintf(stdout, "DEVICE_ACTION_PAIR_VALIDATION_RESULT=%d\n", pair_rc);
        fprintf(stdout,
                "DEVICE_ACTION_LOCKDOWN_SESSION_RESULT rc=%d ssl_required=%d\n",
                pair_rc, session_ssl_required);
        int action_rc = pair_rc;
        if (pair_rc == 0) {
            if (session_ssl_required) {
                struct lockdown_tls_session lockdown_tls;
                int tls_rc = lockdown_tls_enable(
                    &lockdown_tls, handle, endpoint_in, endpoint_out,
                    &peer_mux_rx_ack, source_port, lockdown_port,
                    &send_seq, &recv_next, next_action_mux_packet_id, tls_credentials_path
                );
                if (tls_rc == 0) {
                    next_action_mux_packet_id = lockdown_tls.transport.next_mux_packet_id;
                    action_rc = perform_lockdown_device_action(
                        handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
                        source_port, lockdown_port, &send_seq, &recv_next,
                        &next_action_mux_packet_id, device_action, tls_credentials_path,
                        1, &lockdown_tls
                    );
                    (void)mbedtls_ssl_close_notify(&lockdown_tls.ssl);
                } else {
                    fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=lockdown_tls code=%d\n",
                            device_action, tls_rc);
                    action_rc = tls_rc;
                }
                lockdown_tls_session_free(&lockdown_tls);
            } else {
                action_rc = perform_lockdown_device_action(
                    handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
                    source_port, lockdown_port, &send_seq, &recv_next,
                    &next_action_mux_packet_id, device_action, tls_credentials_path,
                    0, NULL
                );
            }
        } else {
            fprintf(stdout, "DEVICE_ACTION_FAILED action=%s stage=lockdown_authentication code=%d\n",
                    device_action, pair_rc);
        }
        free(action_pair_record);
        return action_rc;
    }

    /* A PairRecord means authenticate first; do not waste the Lockdown
       connection window on dozens of unpaired requests before StartSession. */
    uint16_t next_packet_id = next_lockdown_packet_id;
    if (!pair_record_path || !pair_record_path[0]) {
    /* Some basic values may be readable before pairing. Probe each independently
       so one protected key does not prevent the remaining diagnostics. */

    /* First ask Lockdown for every unpaired value it is willing to expose.
       This is faster and substantially broader than querying only a hard-coded
       short list of keys. */
    int all_values_rc = lockdown_get_dictionary_values(
        handle, endpoint_in, endpoint_out, &peer_mux_rx_ack, source_port, lockdown_port,
        &send_seq, &recv_next, &next_packet_id, NULL
    );

    /* Older iOS builds may reject the dictionary request. Keep the known-key
       probes as a fallback so the basic identity fields remain available. */
    if (all_values_rc != 0) {
        const char *fallback_keys[] = {
            "DeviceName", "DeviceClass", "ProductName", "ProductType", "ProductVersion",
            "BuildVersion", "HardwareModel", "HardwarePlatform", "ModelNumber", "RegionInfo",
            "SerialNumber", "InternationalMobileEquipmentIdentity",
            "InternationalMobileEquipmentIdentity2", "BatteryCurrentCapacity",
            "BatteryIsCharging", "BatteryHealth", "FMMEnabled",
            "DeviceColor", "DeviceRGBColor", "DeviceColorMapPolicy",
            "DeviceEnclosureColor", "DeviceEnclosureRGBColor", "DeviceBackingColor",
            "DeviceBackGlassMaterial", "DeviceCoverGlassColor", "DeviceCoverGlassMaterial",
            "DeviceHousingColor", "DeviceHousingColorUncooked", "DeviceStingHousingColor",
            "DeviceEnclosureMaterial", "ActivationState", "BoardId", "ChipID",
            "UniqueChipID", "CPUArchitecture",
            "BasebandVersion", "BasebandSerialNumber", "WiFiAddress", "BluetoothAddress",
            "EthernetAddress", "TelephonyCapability", "ProductionSOC", "HasSiDP",
            "CycleCount", "BatteryCycleCount", "MaximumCapacityPercent", "MaximumCapacity",
            "DesignCapacity", "NominalChargeCapacity", "AppleRawMaxCapacity",
            "AppleRawCurrentCapacity", "BatteryHealthMetric",
            "PasswordProtected", "UniqueDeviceID"
        };
        for (size_t i = 0; i < sizeof(fallback_keys) / sizeof(fallback_keys[0]); ++i) {
            int value_rc = lockdown_get_value(handle, endpoint_in, endpoint_out,
                                              &peer_mux_rx_ack, source_port, lockdown_port,
                                              &send_seq, &recv_next, &next_packet_id,
                                              fallback_keys[i]);
            if (value_rc == 0) {
                fprintf(stdout, "LOCKDOWN_GETVALUE_OK key=%s\n", fallback_keys[i]);
            } else {
                fprintf(stdout, "LOCKDOWN_GETVALUE_UNAVAILABLE key=%s code=%d\n",
                        fallback_keys[i], value_rc);
            }
        }
    }

    /* These Lockdown domains can expose extra battery-health and storage data
       that does not always appear in the global value dictionary. */
    int battery_values_rc = lockdown_get_dictionary_values(
        handle, endpoint_in, endpoint_out, &peer_mux_rx_ack, source_port, lockdown_port,
        &send_seq, &recv_next, &next_packet_id, "com.apple.mobile.battery"
    );
    int storage_values_rc = lockdown_get_dictionary_values(
        handle, endpoint_in, endpoint_out, &peer_mux_rx_ack, source_port, lockdown_port,
        &send_seq, &recv_next, &next_packet_id, "com.apple.disk_usage"
    );
    fprintf(stdout, "LOCKDOWN_EXTENDED_INFO_RESULT all=%d battery=%d storage=%d\n",
            all_values_rc, battery_values_rc, storage_values_rc);
    } /* PairRecord absent: unpaired reads only */

    if (pair_record_path && pair_record_path[0]) {
        char *pair_record_dict = read_pair_record_dict(pair_record_path);
        if (!pair_record_dict) {
            fprintf(stdout, "LOCKDOWN_PAIR_RECORD_FILE_INVALID\n");
        } else {
            uint16_t pair_first_packet_id = next_packet_id;
            int session_ssl_required = 0;
            int pair_rc = lockdown_pair_with_record(
                handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
                source_port, lockdown_port, &send_seq, &recv_next,
                &next_packet_id, pair_record_dict, &session_ssl_required
            );
            fprintf(stdout, "LOCKDOWN_PAIR_MUX_SEQUENCE first_tx=%u next_tx=%u\n",
                    pair_first_packet_id, next_packet_id);
            fprintf(stdout, "LOCKDOWN_PAIRING_RESULT=%d\n", pair_rc);

            if (pair_rc == 0 && session_ssl_required) {
                struct lockdown_tls_session tls_session;
                int tls_rc = lockdown_tls_enable(
                    &tls_session, handle, endpoint_in, endpoint_out,
                    &peer_mux_rx_ack, source_port, lockdown_port,
                    &send_seq, &recv_next, next_packet_id, tls_credentials_path
                );
                if (tls_rc == 0) {
                    int tls_all_rc = lockdown_tls_get_dictionary_values(&tls_session.ssl, NULL);
                    int tls_battery_rc = lockdown_tls_get_dictionary_values(
                        &tls_session.ssl, "com.apple.mobile.battery"
                    );
                    int tls_storage_rc = lockdown_tls_get_dictionary_values(
                        &tls_session.ssl, "com.apple.disk_usage"
                    );
                    fprintf(stdout,
                            "LOCKDOWN_TLS_SESSION_INFO_RESULT all=%d battery=%d storage=%d\n",
                            tls_all_rc, tls_battery_rc, tls_storage_rc);
                    size_t tls_probe_total = 0;
                    int tls_probe_success = lockdown_tls_probe_known_values(
                        &tls_session.ssl, &tls_probe_total
                    );
                    fprintf(stdout,
                            "LOCKDOWN_TLS_PROBE_COMPLETE success=%d total=%zu\n",
                            tls_probe_success, tls_probe_total);
                    next_packet_id = tls_session.transport.next_mux_packet_id;
                    (void)mbedtls_ssl_close_notify(&tls_session.ssl);
                } else {
                    fprintf(stdout,
                            "LOCKDOWN_TLS_SESSION_INFO_SKIPPED reason=TLS_HANDSHAKE_FAILED code=%d\n",
                            tls_rc);
                }
                lockdown_tls_session_free(&tls_session);
            } else if (pair_rc == 0) {
                next_packet_id = lockdown_probe_known_values(
                    handle, endpoint_in, endpoint_out, &peer_mux_rx_ack,
                    source_port, lockdown_port, &send_seq, &recv_next,
                    next_packet_id
                );
                int session_all_rc = lockdown_get_dictionary_values(
                    handle, endpoint_in, endpoint_out, &peer_mux_rx_ack, source_port, lockdown_port,
                    &send_seq, &recv_next, &next_packet_id, NULL
                );
                    int session_battery_rc = lockdown_get_dictionary_values(
                    handle, endpoint_in, endpoint_out, &peer_mux_rx_ack, source_port, lockdown_port,
                    &send_seq, &recv_next, &next_packet_id, "com.apple.mobile.battery"
                );
                    int session_storage_rc = lockdown_get_dictionary_values(
                    handle, endpoint_in, endpoint_out, &peer_mux_rx_ack, source_port, lockdown_port,
                    &send_seq, &recv_next, &next_packet_id, "com.apple.disk_usage"
                );
                fprintf(stdout,
                        "LOCKDOWN_SESSION_INFO_RESULT all=%d battery=%d storage=%d\n",
                        session_all_rc, session_battery_rc, session_storage_rc);
            }
            free(pair_record_dict);
        }
    }

    // The device handle is closed immediately after this probe. Do not send
    // a synthetic FIN with a guessed mux TX sequence; it can advance the
    // USBMux v2 sequence beyond the next expected value.
    fprintf(stdout, "LOCKDOWN_TCP_CLOSE_ON_USB_RELEASE\n");
    return 0;
}

static int run_probe(uint8_t bus, uint8_t address,
                     const char *pair_record_path,
                     const char *tls_credentials_path,
                     const char *device_action) {
    if (device_action && strcmp(device_action, "mobilebackup2_proxy") == 0) {
        fflush(stdout);
        mobilebackup2_proxy_output_fd = dup(STDOUT_FILENO);
        if (mobilebackup2_proxy_output_fd < 0) {
            fprintf(stderr, "MOBILEBACKUP2_PROXY_FAILED reason=STDOUT_DUP_FAILED errno=%d\n", errno);
            return 2;
        }
        if (dup2(STDERR_FILENO, STDOUT_FILENO) < 0) {
            close(mobilebackup2_proxy_output_fd);
            mobilebackup2_proxy_output_fd = -1;
            return 2;
        }
        setvbuf(stdout, NULL, _IONBF, 0);
    }
    libusb_context *context = NULL;
    libusb_device **devices = NULL;
    libusb_device_handle *handle = NULL;
    libusb_device *target = NULL;
    struct libusb_transfer *rx = NULL;
    unsigned char *rx_buffer = NULL;
    int rc = libusb_init(&context);
    if (rc != 0) {
        print_libusb_error("libusb_init", rc);
        return 10;
    }

    ssize_t count = libusb_get_device_list(context, &devices);
    if (count < 0) {
        print_libusb_error("libusb_get_device_list", (int)count);
        libusb_exit(context);
        return 11;
    }

    for (ssize_t i = 0; i < count; ++i) {
        struct libusb_device_descriptor d;
        if (libusb_get_device_descriptor(devices[i], &d) != 0) continue;
        if (d.idVendor == APPLE_VID &&
            libusb_get_bus_number(devices[i]) == bus &&
            libusb_get_device_address(devices[i]) == address) {
            target = devices[i];
            break;
        }
    }

    if (!target) {
        fprintf(stderr, "APPLE_USB_DEVICE_NOT_FOUND bus=%u address=%u\n", bus, address);
        libusb_free_device_list(devices, 1);
        libusb_exit(context);
        return 12;
    }

    int config_value = 0, interface_number = -1;
    uint8_t ep_in = 0, ep_out = 0;
    rc = find_mux_target(target, &config_value, &interface_number, &ep_in, &ep_out);
    if (rc != 0) {
        print_libusb_error("find Apple usbmux interface", rc);
        libusb_free_device_list(devices, 1);
        libusb_exit(context);
        return 13;
    }

    rc = libusb_open(target, &handle);
    if (rc != 0) {
        print_libusb_error("libusb_open", rc);
        libusb_free_device_list(devices, 1);
        libusb_exit(context);
        return 14;
    }

    int current_config = 0;
    rc = libusb_get_configuration(handle, &current_config);
    if (rc != 0) {
        print_libusb_error("libusb_get_configuration", rc);
        goto cleanup;
    }
    fprintf(stdout, "USB_CONFIG current=%d target=%d interface=%d ep_in=0x%02x ep_out=0x%02x\n",
            current_config, config_value, interface_number, ep_in, ep_out);
    fflush(stdout);

    if (current_config != config_value) {
        // Android kernels may not implement GETDRIVER reliably. Do not rely on
        // kernel_driver_active()==1 before issuing DISCONNECT for each interface.
        detach_configuration_interfaces(handle, target, current_config, "current");
        detach_configuration_interfaces(handle, target, config_value, "target");

        rc = libusb_set_configuration(handle, config_value);
        if (rc == LIBUSB_ERROR_BUSY) {
            fprintf(stdout, "USB_CONFIG_RETRY reason=BUSY\n");
            fflush(stdout);
            usleep(250000);
            detach_configuration_interfaces(handle, target, current_config, "retry-current");
            detach_configuration_interfaces(handle, target, config_value, "retry-target");
            rc = libusb_set_configuration(handle, config_value);
        }
        if (rc != 0) {
            print_libusb_error("libusb_set_configuration", rc);
            fprintf(stdout, "USB_CONFIG_SWITCH_FAILED current=%d target=%d interface=%d\n",
                    current_config, config_value, interface_number);
            goto cleanup;
        }
        fprintf(stdout, "USB_CONFIG_SWITCH_OK from=%d to=%d\n",
                current_config, config_value);
        fflush(stdout);
    }

    rc = libusb_claim_interface(handle, interface_number);
    if (rc != 0) {
        print_libusb_error("libusb_claim_interface", rc);
        goto cleanup;
    }

    rx_buffer = (unsigned char *)calloc(1, RX_CAPACITY);
    rx = libusb_alloc_transfer(0);
    if (!rx_buffer || !rx) {
        rc = LIBUSB_ERROR_NO_MEM;
        print_libusb_error("allocate USB receive transfer", rc);
        libusb_release_interface(handle, interface_number);
        goto cleanup;
    }

    struct rx_state state;
    memset(&state, 0, sizeof(state));
    libusb_fill_bulk_transfer(rx, handle, ep_in, rx_buffer, RX_CAPACITY,
                              rx_complete, &state, 7000);
    rc = libusb_submit_transfer(rx);
    if (rc != 0) {
        print_libusb_error("libusb_submit_transfer(IN)", rc);
        libusb_release_interface(handle, interface_number);
        goto cleanup;
    }

    // usbmux MUX_PROTO_VERSION (legacy header + version payload).
    unsigned char version_request[20] = {
        0x00,0x00,0x00,0x00, 0x00,0x00,0x00,0x14,
        0x00,0x00,0x00,0x02, 0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00
    };
    rc = send_packet(handle, ep_out, version_request, sizeof(version_request));
    if (rc != 0) {
        print_libusb_error("send usbmux VERSION", rc);
        cancel_rx_and_wait(context, rx, &state);
        libusb_release_interface(handle, interface_number);
        goto cleanup;
    }

    uint32_t major = 0, minor = 0;
    int version_found = 0;
    int skipped_control_frames = 0;

    // Modern iPhones can send a MUX_PROTO_CONTROL notification before the
    // MUX_PROTO_VERSION reply. It is an ordinary usbmux frame, not a bad
    // version packet. Match usbmuxd's state machine: consume control frames
    // and keep waiting for protocol 0 (VERSION).
    for (int attempt = 0; attempt < 16; ++attempt) {
        while (!state.done) {
            struct timeval timeout = {0, 100000};
            rc = libusb_handle_events_timeout_completed(context, &timeout, &state.done);
            if (rc != 0 && rc != LIBUSB_ERROR_INTERRUPTED) {
                print_libusb_error("libusb_handle_events during VERSION", rc);
                break;
            }
        }

        if (!state.done || state.status != LIBUSB_TRANSFER_COMPLETED) {
            fprintf(stderr, "USBMUX_NO_REPLY status=%d received=%d after_skipped_control=%d\n",
                    state.status, state.actual_length, skipped_control_frames);
            cancel_rx_and_wait(context, rx, &state);
            libusb_release_interface(handle, interface_number);
            rc = LIBUSB_ERROR_TIMEOUT;
            goto cleanup;
        }

        int received = state.actual_length;
        if (received < 8) {
            fprintf(stderr, "USBMUX_SHORT_HEADER bytes=%d\n", received);
            libusb_release_interface(handle, interface_number);
            rc = LIBUSB_ERROR_IO;
            goto cleanup;
        }

        uint32_t protocol = get_be32(rx_buffer);
        uint32_t packet_length = get_be32(rx_buffer + 4);

        if (packet_length < 8 || packet_length > (uint32_t)received) {
            fprintf(stderr,
                    "USBMUX_BAD_FRAME_LENGTH protocol=%u declared=%u received=%d\n",
                    protocol, packet_length, received);
            libusb_release_interface(handle, interface_number);
            rc = LIBUSB_ERROR_IO;
            goto cleanup;
        }

        /* Some iOS builds can deliver queued protocol-6 TCP data from the
         * previous mux session before replying to a new VERSION request.
         * These packets are not VERSION replies and must not abort negotiation.
         * Accept only complete, correctly framed TCP packets (16-byte mux
         * header + 20-byte TCP header) plus the known 24-byte short notification;
         * discard them and keep the IN transfer armed for the VERSION reply. */
        if (protocol == 6 && get_be32(rx_buffer + 8) == 0xfeedface &&
            received == (int)packet_length &&
            (packet_length == 24 || packet_length >= 36)) {
            const int short_notification = packet_length == 24;
            fprintf(stdout,
                    short_notification
                        ? "USBMUX_PRE_VERSION_SHORT_TCP_SKIPPED length=%u bytes=%d prefix="
                        : "USBMUX_PRE_VERSION_QUEUED_TCP_SKIPPED length=%u bytes=%d prefix=",
                    packet_length, received);
            for (int i = 0; i < received && i < 32; ++i)
                fprintf(stdout, "%02x", rx_buffer[i]);
            fprintf(stdout, "\n");
            fflush(stdout);

            state.done = 0;
            state.status = LIBUSB_TRANSFER_ERROR;
            state.actual_length = 0;
            memset(rx_buffer, 0, RX_CAPACITY);
            libusb_fill_bulk_transfer(rx, handle, ep_in, rx_buffer, RX_CAPACITY,
                                      rx_complete, &state, 7000);
            rc = libusb_submit_transfer(rx);
            if (rc != 0) {
                print_libusb_error("re-arm USB receive after pre-version TCP frame", rc);
                libusb_release_interface(handle, interface_number);
                goto cleanup;
            }
            continue;
        }

        if (protocol == 1) { /* MUX_PROTO_CONTROL */
            ++skipped_control_frames;
            fprintf(stdout,
                    "USBMUX_PRE_VERSION_CONTROL_SKIPPED length=%u bytes=%d prefix=",
                    packet_length, received);
            for (int i = 0; i < received && i < 20; ++i)
                fprintf(stdout, "%02x", rx_buffer[i]);
            fprintf(stdout, "\n");
            fflush(stdout);

            state.done = 0;
            state.status = LIBUSB_TRANSFER_ERROR;
            state.actual_length = 0;
            memset(rx_buffer, 0, RX_CAPACITY);
            libusb_fill_bulk_transfer(rx, handle, ep_in, rx_buffer, RX_CAPACITY,
                                      rx_complete, &state, 7000);
            rc = libusb_submit_transfer(rx);
            if (rc != 0) {
                print_libusb_error("re-arm USB receive after control frame", rc);
                libusb_release_interface(handle, interface_number);
                goto cleanup;
            }
            continue;
        }

        if (protocol != 0) {
            fprintf(stderr,
                    "USBMUX_UNEXPECTED_PRE_VERSION_PROTOCOL protocol=%u length=%u bytes=%d\n",
                    protocol, packet_length, received);
            for (int i = 0; i < received && i < 32; ++i)
                fprintf(stderr, "%02x", rx_buffer[i]);
            fprintf(stderr, "\n");
            libusb_release_interface(handle, interface_number);
            rc = LIBUSB_ERROR_IO;
            goto cleanup;
        }

        if (packet_length < 20 || received < 20) {
            fprintf(stderr,
                    "USBMUX_SHORT_VERSION_REPLY length=%u bytes=%d\n",
                    packet_length, received);
            libusb_release_interface(handle, interface_number);
            rc = LIBUSB_ERROR_IO;
            goto cleanup;
        }

        major = get_be32(rx_buffer + 8);
        minor = get_be32(rx_buffer + 12);
        if (major != 1 && major != 2) {
            fprintf(stderr,
                    "USBMUX_BAD_VERSION major=%u minor=%u protocol=%u length=%u bytes=%d\n",
                    major, minor, protocol, packet_length, received);
            libusb_release_interface(handle, interface_number);
            rc = LIBUSB_ERROR_IO;
            goto cleanup;
        }

        version_found = 1;
        break;
    }

    if (!version_found) {
        fprintf(stderr,
                "USBMUX_VERSION_REPLY_NOT_FOUND skipped_control_frames=%d\n",
                skipped_control_frames);
        cancel_rx_and_wait(context, rx, &state);
        libusb_release_interface(handle, interface_number);
        rc = LIBUSB_ERROR_TIMEOUT;
        goto cleanup;
    }

    fprintf(stdout,
            "USBMUX_VERSION_REPLY_OK version=%u.%u skipped_control_frames=%d\n",
            major, minor, skipped_control_frames);
    fflush(stdout);

    if (major >= 2) {
        unsigned char setup[17] = {
            0x00,0x00,0x00,0x02, 0x00,0x00,0x00,0x11,
            0xfe,0xed,0xfa,0xce, 0x00,0x00,0xff,0xff, 0x07
        };
        rc = send_packet(handle, ep_out, setup, sizeof(setup));
        if (rc != 0) print_libusb_error("send usbmux SETUP", rc);
        else {
            int lockdown_rc = probe_lockdown_tcp(
                handle, ep_in, ep_out, pair_record_path, tls_credentials_path,
                device_action
            );
            fprintf(stdout, "LOCKDOWN_TCP_PROBE_RESULT=%d\n", lockdown_rc);
        }
    }

    fprintf(stdout, "USBMUX_HANDSHAKE_OK version=%u.%u configuration=%d interface=%d ep_in=0x%02x ep_out=0x%02x\n",
            major, minor, config_value, interface_number, ep_in, ep_out);
    fflush(stdout);
    libusb_release_interface(handle, interface_number);
    rc = 0;

cleanup:
    if (rx) libusb_free_transfer(rx);
    free(rx_buffer);
    if (handle) libusb_close(handle);
    if (devices) libusb_free_device_list(devices, 1);
    libusb_exit(context);
    return rc == 0 ? 0 : 20;
}



/* Ordinary TCP Lockdown transport over upstream usbmuxd + iproxy. */
static int lockdown_socket_write_all(int fd, const unsigned char *data, size_t length) {
    size_t offset = 0;
    while (offset < length) {
        ssize_t n = send(fd, data + offset, length - offset, MSG_NOSIGNAL);
        if (n > 0) { offset += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        return -1;
    }
    return 0;
}

static int lockdown_socket_read_exact(int fd, unsigned char *data, size_t length) {
    size_t offset = 0;
    while (offset < length) {
        ssize_t n = recv(fd, data + offset, length - offset, 0);
        if (n > 0) { offset += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        return -1;
    }
    return 0;
}

static int lockdown_tcp_exchange_xml(int fd, const char *request,
                                     char *response, size_t response_capacity) {
    if (fd < 0 || !request || !response || response_capacity < 2) return -1;
    size_t request_length = strlen(request);
    if (request_length == 0 || request_length > 32768 || request_length > UINT32_MAX)
        return -1;
    unsigned char prefix[4];
    put_be32(prefix, (uint32_t)request_length);
    if (lockdown_socket_write_all(fd, prefix, sizeof(prefix)) != 0 ||
        lockdown_socket_write_all(fd, (const unsigned char *)request, request_length) != 0)
        return -1;
    if (lockdown_socket_read_exact(fd, prefix, sizeof(prefix)) != 0) return -1;
    uint32_t response_length = get_be32(prefix);
    if (response_length == 0 || response_length >= response_capacity ||
        response_length > LOCKDOWN_STREAM_CAPACITY) return -1;
    if (lockdown_socket_read_exact(fd, (unsigned char *)response, response_length) != 0)
        return -1;
    response[response_length] = '\0';
    return 0;
}

static int lockdown_tcp_start_session(int fd, const char *pair_record_dict,
                                      int *ssl_enabled) {
    char host_id[160], system_buid[160];
    if (lockdown_xml_string_value(pair_record_dict, "HostID", host_id, sizeof(host_id)) != 0 ||
        lockdown_xml_string_value(pair_record_dict, "SystemBUID", system_buid, sizeof(system_buid)) != 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_FAILED reason=PAIR_RECORD_HOST_FIELDS_MISSING\n");
        return -1;
    }
    char request[1024];
    int n = snprintf(request, sizeof(request),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>StartSession</string>"
        "<key>HostID</key><string>%s</string>"
        "<key>SystemBUID</key><string>%s</string>"
        "</dict></plist>", host_id, system_buid);
    if (n <= 0 || (size_t)n >= sizeof(request)) return -1;
    char response[8192];
    if (lockdown_tcp_exchange_xml(fd, request, response, sizeof(response)) != 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_TRANSPORT_ERROR transport=iproxy_tcp\n");
        return -1;
    }
    char error[128] = "";
    if (lockdown_xml_string_value(response, "Error", error, sizeof(error)) == 0) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_REJECTED error=%s transport=iproxy_tcp\n", error);
        return strcmp(error, "InvalidHostID") == 0 ? 2 : 1;
    }
    char session_id[256] = "";
    (void)lockdown_xml_string_value(response, "SessionID", session_id, sizeof(session_id));
    int requires_ssl = lockdown_xml_boolean_value(response, "EnableSessionSSL");
    if (!session_id[0] || requires_ssl < 0) return -1;
    if (ssl_enabled) *ssl_enabled = requires_ssl;
    fprintf(stdout, "LOCKDOWN_START_SESSION_OK enable_ssl=%d session_id_present=1 transport=iproxy_tcp\n",
            requires_ssl);
    return 0;
}

static int lockdown_tcp_send_pair(int fd, const char *pair_record_dict) {
    const char *prefix =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>Pair</string>"
        "<key>ProtocolVersion</key><string>2</string>"
        "<key>PairRecord</key>";
    const char *suffix =
        "<key>PairingOptions</key><dict>"
        "<key>ExtendedPairingErrors</key><true/>"
        "</dict></dict></plist>";
    size_t length = strlen(prefix) + strlen(pair_record_dict) + strlen(suffix);
    char *request = (char *)malloc(length + 1);
    if (!request) return -1;
    snprintf(request, length + 1, "%s%s%s", prefix, pair_record_dict, suffix);
    char response[32768];
    int rc = lockdown_tcp_exchange_xml(fd, request, response, sizeof(response));
    free(request);
    if (rc != 0) return -1;
    char error[128] = "";
    if (lockdown_xml_string_value(response, "Error", error, sizeof(error)) == 0) {
        if (strcmp(error, "PairingDialogResponsePending") == 0) return 2;
        if (strcmp(error, "UserDeniedPairing") == 0) return 3;
        if (strcmp(error, "PasswordProtected") == 0) return 4;
        fprintf(stdout, "LOCKDOWN_PAIR_REJECTED error=%s\n", error);
        return 1;
    }
    if (lockdown_response_success(response, "Pair")) {
        fprintf(stdout, "LOCKDOWN_PAIR_OK transport=iproxy_tcp\n");
        return 0;
    }
    lockdown_log_error("LOCKDOWN_PAIR", response);
    return 1;
}

static int lockdown_tcp_pair_with_record(int fd, const char *pair_record_dict,
                                         int *ssl_enabled) {
    int rc = lockdown_tcp_start_session(fd, pair_record_dict, ssl_enabled);
    if (rc == 0) {
        fprintf(stdout, "LOCKDOWN_PAIRING_ALREADY_VALID source=StartSession transport=iproxy_tcp\n");
        return 0;
    }
    if (rc != 2) {
        fprintf(stdout, "LOCKDOWN_AUTHENTICATION_FAILED_NO_PAIR_FALLBACK rc=%d transport=iproxy_tcp\n", rc);
        return rc;
    }
    fprintf(stdout, "LOCKDOWN_START_SESSION_REQUIRES_PAIR reason=InvalidHostID transport=iproxy_tcp\n");
    for (unsigned int attempt = 0; attempt < 90; ++attempt) {
        rc = lockdown_tcp_send_pair(fd, pair_record_dict);
        if (rc == 0) break;
        if (rc == 2) {
            if (attempt == 0)
                fprintf(stdout, "LOCKDOWN_PAIR_WAITING_FOR_USER timeout_seconds=90 transport=iproxy_tcp\n");
            sleep(1);
            continue;
        }
        return rc < 0 ? rc : 1;
    }
    if (rc != 0) {
        fprintf(stdout, "LOCKDOWN_PAIR_WAIT_TIMEOUT seconds=90 transport=iproxy_tcp\n");
        return 1;
    }
    return lockdown_tcp_start_session(fd, pair_record_dict, ssl_enabled);
}

static int run_upstream_tls_probe(const char *host, uint16_t port,
                                  const char *pair_record_path,
                                  const char *tls_credentials_path) {
    setvbuf(stdout, NULL, _IONBF, 0);
    if (!host || !*host || !pair_record_path || !tls_credentials_path) return 2;
    char *pair_record_dict = read_pair_record_dict(pair_record_path);
    if (!pair_record_dict) {
        fprintf(stdout, "UPSTREAM_TLS_PROBE_FAILED reason=PAIR_RECORD_INVALID\n");
        return 3;
    }
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) {
        fprintf(stdout, "UPSTREAM_TLS_PROBE_FAILED stage=socket errno=%d\n", errno);
        free(pair_record_dict);
        return 4;
    }
    struct timeval timeout = {20, 0};
    (void)setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    struct sockaddr_in address;
    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    if (inet_pton(AF_INET, host, &address.sin_addr) != 1 ||
        connect(fd, (struct sockaddr *)&address, sizeof(address)) != 0) {
        fprintf(stdout, "UPSTREAM_TLS_PROBE_FAILED stage=connect host=%s port=%u errno=%d\n",
                host, port, errno);
        close(fd); free(pair_record_dict); return 5;
    }
    fprintf(stdout, "UPSTREAM_TLS_TCP_CONNECTED host=%s port=%u transport=iproxy_tcp\n", host, port);
    const char *query =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        "<plist version=\"1.0\"><dict>"
        "<key>Label</key><string>DroidTools</string>"
        "<key>Request</key><string>QueryType</string>"
        "</dict></plist>";
    char response[LOCKDOWN_STREAM_CAPACITY + 1];
    int rc = lockdown_tcp_exchange_xml(fd, query, response, sizeof(response));
    if (rc != 0 || !strstr(response, "com.apple.mobile.lockdown")) {
        fprintf(stdout, "UPSTREAM_TLS_PROBE_FAILED stage=query_type transport=iproxy_tcp rc=%d\n", rc);
        close(fd); free(pair_record_dict); return 6;
    }
    fprintf(stdout, "UPSTREAM_LOCKDOWN_QUERYTYPE_OK type=com.apple.mobile.lockdown transport=iproxy_tcp\n");
    int ssl_enabled = 0;
    rc = lockdown_tcp_pair_with_record(fd, pair_record_dict, &ssl_enabled);
    if (rc != 0) {
        fprintf(stdout, "UPSTREAM_TLS_PROBE_FAILED stage=start_session rc=%d\n", rc);
        close(fd); free(pair_record_dict); return 7;
    }
    fprintf(stdout, "LOCKDOWN_PAIRING_RESULT=0 transport=iproxy_tcp\n");
    if (!ssl_enabled) {
        fprintf(stdout, "LOCKDOWN_START_SESSION_PLAINTEXT_ALLOWED transport=iproxy_tcp\n");
        close(fd); free(pair_record_dict); return 0;
    }
    fprintf(stdout, "LOCKDOWN_START_SESSION_TLS_REQUIRED transport=iproxy_tcp\n");
    struct lockdown_tls_session tls_session;
    lockdown_tls_socket_fd = fd;
    rc = lockdown_tls_enable(&tls_session, NULL, 0, 0, NULL, 0, 0,
                             NULL, NULL, 0, tls_credentials_path);
    lockdown_tls_socket_fd = -1;
    if (rc != 0) {
        fprintf(stdout, "UPSTREAM_TLS_PROBE_FAILED stage=tls_handshake rc=%d\n", rc);
        lockdown_tls_session_free(&tls_session);
        close(fd); free(pair_record_dict); return 8;
    }
    int product_rc = lockdown_tls_get_value(&tls_session.ssl, "ProductType");
    int version_rc = lockdown_tls_get_value(&tls_session.ssl, "ProductVersion");
    fprintf(stdout, "UPSTREAM_TLS_LOCKDOWN_GETVALUE product_type=%d product_version=%d\n",
            product_rc, version_rc);
    (void)mbedtls_ssl_close_notify(&tls_session.ssl);
    lockdown_tls_session_free(&tls_session);
    close(fd); free(pair_record_dict);
    fprintf(stdout, "UPSTREAM_TLS_PROBE_COMPLETE success=1 transport=iproxy_tcp\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 6 && strcmp(argv[1], "upstream_tls_probe") == 0) {
        char *end = NULL;
        long port = strtol(argv[3], &end, 10);
        if (!end || *end || port <= 0 || port > 65535) return 2;
        return run_upstream_tls_probe(argv[2], (uint16_t)port, argv[4], argv[5]);
    }
    if (argc < 3 || argc > 6) {
        fprintf(stderr, "usage: droidmux_probe BUS ADDRESS [PAIR_RECORD_DICT_FILE|- [TLS_CREDENTIALS_PEM_FILE|- [ACTION]]]\n");
        return 2;
    }
    char *end = NULL;
    long bus = strtol(argv[1], &end, 10);
    if (!end || *end || bus < 0 || bus > 255) return 2;
    long address = strtol(argv[2], &end, 10);
    if (!end || *end || address < 0 || address > 255) return 2;
    return run_probe((uint8_t)bus, (uint8_t)address,
                     argc >= 4 && strcmp(argv[3], "-") != 0 ? argv[3] : NULL,
                     argc >= 5 && strcmp(argv[4], "-") != 0 ? argv[4] : NULL,
                     argc >= 6 ? argv[5] : NULL);
}
