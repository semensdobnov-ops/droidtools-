#include <stdio.h>
#include <stdlib.h>
#include <usbmuxd.h>

int main(void)
{
    usbmuxd_device_info_t *devices = NULL;
    int count = usbmuxd_get_device_list(&devices);
    if (count < 0) {
        fprintf(stderr, "USBMUXD_CLIENT_ERROR=%d\n", count);
        if (devices) {
            usbmuxd_device_list_free(&devices);
        }
        return 2;
    }

    printf("USBMUXD_CLIENT_DEVICES=%d\n", count);
    for (int i = 0; i < count; ++i) {
        const char *transport = devices[i].conn_type == CONNECTION_TYPE_USB ? "USB" : "NETWORK";
        printf("USBMUXD_CLIENT_DEVICE index=%d product_id=0x%04x transport=%s\n",
               i, (unsigned int)devices[i].product_id, transport);
    }

    if (devices) {
        usbmuxd_device_list_free(&devices);
    }
    return 0;
}
