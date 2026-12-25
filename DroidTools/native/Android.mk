DROIDMUX_PATH := $(call my-dir)
LOCAL_PATH := $(DROIDMUX_PATH)
LIBUSB_ROOT := $(DROIDMUX_PATH)/libusb
MBEDTLS_ROOT := $(DROIDMUX_PATH)/mbedtls
MBEDTLS_BUILD := $(DROIDMUX_PATH)/mbedtls-build

include $(LIBUSB_ROOT)/android/jni/libusb.mk

# libusb.mk changes LOCAL_PATH; restore the helper directory before declaring
# the prebuilt mbedTLS archives so NDK resolves them from native/mbedtls-build.
LOCAL_PATH := $(DROIDMUX_PATH)

include $(CLEAR_VARS)
LOCAL_MODULE := mbedcrypto
LOCAL_SRC_FILES := mbedtls-build/library/libmbedcrypto.a
LOCAL_EXPORT_C_INCLUDES := $(MBEDTLS_ROOT)/include
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := mbedx509
LOCAL_SRC_FILES := mbedtls-build/library/libmbedx509.a
LOCAL_EXPORT_C_INCLUDES := $(MBEDTLS_ROOT)/include
LOCAL_STATIC_LIBRARIES := mbedcrypto
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := mbedtls
LOCAL_SRC_FILES := mbedtls-build/library/libmbedtls.a
LOCAL_EXPORT_C_INCLUDES := $(MBEDTLS_ROOT)/include
LOCAL_STATIC_LIBRARIES := mbedx509 mbedcrypto
include $(PREBUILT_STATIC_LIBRARY)

LOCAL_PATH := $(DROIDMUX_PATH)
include $(CLEAR_VARS)
LOCAL_MODULE := droidmux_probe
LOCAL_SRC_FILES := usbmux_probe.c
LOCAL_C_INCLUDES += $(LIBUSB_ROOT)/libusb $(MBEDTLS_ROOT)/include
LOCAL_SHARED_LIBRARIES += libusb1.0
LOCAL_STATIC_LIBRARIES += mbedtls mbedx509 mbedcrypto
LOCAL_LDLIBS += -llog
LOCAL_CFLAGS += -O2 -Wall -Wextra -DMBEDTLS_DEBUG_C -Werror=implicit-function-declaration
include $(BUILD_EXECUTABLE)
