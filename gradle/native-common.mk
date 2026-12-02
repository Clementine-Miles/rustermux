# The NDK also enables stack protection, Fortify and SHA-1 build IDs.
RUSTERMUX_NATIVE_CFLAGS := -fvisibility=hidden
RUSTERMUX_STRICT_CFLAGS := -std=c11 -Wall -Wextra -Werror
RUSTERMUX_NATIVE_LDFLAGS := -Wl,-z,max-page-size=16384,-z,relro,-z,now,-z,noexecstack -Wl,--exclude-libs,ALL
