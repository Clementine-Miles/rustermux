LOCAL_PATH:= $(call my-dir)
include $(LOCAL_PATH)/../../../../gradle/native-common.mk

include $(CLEAR_VARS)
LOCAL_LDLIBS := -llog
LOCAL_MODULE := local-socket
LOCAL_SRC_FILES := local-socket.cpp
LOCAL_CPPFLAGS := $(RUSTERMUX_NATIVE_CFLAGS)
LOCAL_LDFLAGS := $(RUSTERMUX_NATIVE_LDFLAGS)
include $(BUILD_SHARED_LIBRARY)
