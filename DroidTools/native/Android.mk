DROIDMUX_PATH := $(call my-dir)
LOCAL_PATH := $(DROIDMUX_PATH)
LIBUSB_ROOT := $(DROIDMUX_PATH)/libusb

include $(LIBUSB_ROOT)/android/jni/libusb.mk

LOCAL_PATH := $(DROIDMUX_PATH)
include $(CLEAR_VARS)
LOCAL_MODULE := droidmux_probe
LOCAL_SRC_FILES := usbmux_probe.c
LOCAL_C_INCLUDES += $(LIBUSB_ROOT)/libusb
LOCAL_SHARED_LIBRARIES += libusb1.0
LOCAL_LDLIBS += -llog
LOCAL_CFLAGS += -O2 -Wall -Wextra -Werror=implicit-function-declaration
include $(BUILD_EXECUTABLE)
