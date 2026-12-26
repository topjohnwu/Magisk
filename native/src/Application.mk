APP_BUILD_SCRIPT := src/Android.mk
APP_CFLAGS       := -Wall -Oz -fomit-frame-pointer -D_FILE_OFFSET_BITS=64
# Zygisk unloads itself from apps, but is built as an executable, so nothing unregisters its
# exit handlers on dlclose. Don't register any, or apps crash in them when they call exit().
APP_CPPFLAGS     := -std=c++23 -fno-c++-static-destructors
APP_STL          := none
APP_PLATFORM     := android-24
APP_THIN_ARCHIVE := true
APP_STRIP_MODE   := --strip-all

ifdef MAGISK_DEBUG

NDK_APP_OUT 	 := ./obj/debug
APP_CFLAGS       += -flto=thin -gdwarf-4 -DMAGISK_DEBUG=1
APP_LDFLAGS      += -flto=thin

else

NDK_APP_OUT 	 := ./obj/release
APP_CFLAGS       += -flto -DMAGISK_DEBUG=0
APP_LDFLAGS      += -flto -Wl,--icf=all

endif

ifdef B_CRT0

# Disable all security and debugging features
APP_CFLAGS       += -fno-unwind-tables -fno-asynchronous-unwind-tables -fno-stack-protector -fno-threadsafe-statics -U_FORTIFY_SOURCE
# Override output folder to make sure all dependencies are rebuilt with new CFLAGS
NDK_APP_OUT      := $(NDK_APP_OUT)-nolibc

endif
