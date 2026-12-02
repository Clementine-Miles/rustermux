LOCAL_PATH := $(call my-dir)
include $(LOCAL_PATH)/../../../../../gradle/native-common.mk

include $(CLEAR_VARS)
LOCAL_MODULE := termux-api-client
LOCAL_SRC_FILES := termux-api.c
LOCAL_CFLAGS := $(RUSTERMUX_NATIVE_CFLAGS) $(RUSTERMUX_STRICT_CFLAGS) -fPIE -pthread
LOCAL_LDFLAGS := $(RUSTERMUX_NATIVE_LDFLAGS) -pie -pthread
include $(BUILD_EXECUTABLE)
