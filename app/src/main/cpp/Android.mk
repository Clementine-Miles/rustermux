LOCAL_PATH:= $(call my-dir)
include $(LOCAL_PATH)/../../../../gradle/native-common.mk

include $(CLEAR_VARS)
LOCAL_MODULE := libtermux-bootstrap
LOCAL_SRC_FILES := termux-bootstrap-zip.S termux-bootstrap.c
LOCAL_C_INCLUDES := $(TERMUX_BOOTSTRAP_DIR)
LOCAL_CFLAGS := $(RUSTERMUX_NATIVE_CFLAGS) $(RUSTERMUX_STRICT_CFLAGS) -Os
LOCAL_LDFLAGS := $(RUSTERMUX_NATIVE_LDFLAGS)
include $(BUILD_SHARED_LIBRARY)

include $(LOCAL_PATH)/termux-api/Android.mk
