/*
 * uinput_touch.c — create a virtual touchscreen on /dev/uinput and inject
 * gestures through it.
 *
 * Why this exists: /dev/uinput is root:GID 0660 on the tested devices, and the
 * app's uid is not in that group, so the app can never open the node itself.
 * Java also cannot issue ioctl() (libcore.io.Libcore.os is a BlockGuardOs with
 * no ioctl method). A JNI library is therefore the only way to reach uinput.
 *
 * The library does NOT require root by itself: it opens /dev/uinput and
 * reports failure honestly if the permission check refuses it. Callers are
 * expected to hand it a file descriptor opened privileged, which lets the
 * same code work both in-process (if a device ever grants access) and behind
 * a root helper.
 */

#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>
#include <stdio.h>
#include <time.h>
#include <linux/uinput.h>

#define TAG "uinput_touch"

/* Capability ioctls need an int argument pointer. */
static int uinput_ioctl_bit(int fd, unsigned long req, int bit) {
    return ioctl(fd, req, (void *) (intptr_t) (int) bit);
}

/*
 * Build the virtual device: capabilities, geometry, name.
 * absXMax/absYMax are the touchscreen's native range; the framework maps them
 * onto the display, so they should equal the screen size in pixels.
 */
static int uinput_setup(int fd, int absXMax, int absYMax, int pressure) {
    if (uinput_ioctl_bit(fd, UI_SET_EVBIT, EV_KEY) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_EVBIT, EV_ABS) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_EVBIT, EV_SYN) < 0) return -1;

    if (uinput_ioctl_bit(fd, UI_SET_KEYBIT, BTN_TOUCH) < 0) return -1;

    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_X) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_Y) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_MT_SLOT) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_MT_TRACKING_ID) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_MT_POSITION_X) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_MT_POSITION_Y) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_MT_TOUCH_MAJOR) < 0) return -1;
    if (uinput_ioctl_bit(fd, UI_SET_ABSBIT, ABS_MT_PRESSURE) < 0) return -1;

    /* Direct: the framework treats it as a touchscreen, not a mouse. */
    uinput_ioctl_bit(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT);

    struct uinput_abs_setup abs;
    int axes[][3] = {
        {ABS_X, 0, absXMax},
        {ABS_Y, 0, absYMax},
        {ABS_MT_POSITION_X, 0, absXMax},
        {ABS_MT_POSITION_Y, 0, absYMax},
        {ABS_MT_SLOT, 0, 9},
        {ABS_MT_TOUCH_MAJOR, 0, 255},
        {ABS_MT_PRESSURE, 0, pressure > 0 ? pressure : 255},
        {ABS_MT_TRACKING_ID, 0, 65535},
    };
    for (size_t i = 0; i < sizeof(axes) / sizeof(axes[0]); i++) {
        memset(&abs, 0, sizeof(abs));
        abs.code = (__u16) axes[i][0];
        abs.absinfo.minimum = axes[i][1];
        abs.absinfo.maximum = axes[i][2];
        if (ioctl(fd, UI_ABS_SETUP, &abs) < 0) return -1;
    }

    struct uinput_setup setup;
    memset(&setup, 0, sizeof(setup));
    setup.id.bustype = BUS_VIRTUAL;
    setup.id.vendor = 0x1;
    setup.id.product = 0x1;
    setup.id.version = 1;
    snprintf(setup.name, UINPUT_MAX_NAME_SIZE, "vmharvest-touch");
    /* NOTE: ff_effects_max stays 0 — no force feedback. */

    if (ioctl(fd, UI_DEV_SETUP, &setup) < 0) return -1;
    if (ioctl(fd, UI_DEV_CREATE) < 0) return -1;
    return 0;
}

static int emit(int fd, __u16 type, __u16 code, __s32 value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type;
    ev.code = code;
    ev.value = value;
    ssize_t n = write(fd, &ev, sizeof(ev));
    return n == (ssize_t) sizeof(ev) ? 0 : -1;
}

static int touch_down(int fd, int x, int y, int tid) {
    if (emit(fd, EV_ABS, ABS_MT_SLOT, 0)) return -1;
    if (emit(fd, EV_ABS, ABS_MT_TRACKING_ID, tid)) return -1;
    if (emit(fd, EV_ABS, ABS_MT_POSITION_X, x)) return -1;
    if (emit(fd, EV_ABS, ABS_MT_POSITION_Y, y)) return -1;
    if (emit(fd, EV_ABS, ABS_MT_TOUCH_MAJOR, 6)) return -1;
    if (emit(fd, EV_ABS, ABS_MT_PRESSURE, 60)) return -1;
    if (emit(fd, EV_KEY, BTN_TOUCH, 1)) return -1;
    return emit(fd, EV_SYN, SYN_REPORT, 0);
}

static int touch_lift(int fd) {
    if (emit(fd, EV_ABS, ABS_MT_SLOT, 0)) return -1;
    if (emit(fd, EV_ABS, ABS_MT_TRACKING_ID, -1)) return -1;
    if (emit(fd, EV_KEY, BTN_TOUCH, 0)) return -1;
    return emit(fd, EV_SYN, SYN_REPORT, 0);
}

static void sleep_ms(int ms) {
    if (ms <= 0) return;
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = (long) (ms % 1000) * 1000000L;
    nanosleep(&ts, NULL);
}

/* ---------------------------------------------------------------- JNI ---- */

#define CAP_ABS_X 0x35
#define CAP_ABS_Y 0x36

/*
 * Creates the uinput fd and registers the device.
 * Returns the fd, or -errno on failure. Caller owns the fd.
 */
JNIEXPORT jint JNICALL
Java_com_vmharvest_agent_engine_UinputNative_open(JNIEnv *env, jclass clazz,
                                                  jint width, jint height) {
    (void) env;
    (void) clazz;
    int fd = open("/dev/uinput", O_RDWR | O_NONBLOCK);
    if (fd < 0) return -errno;

    if (uinput_setup(fd, width, height, 255) < 0) {
        int err = errno;
        close(fd);
        return -(err ? err : EIO);
    }

    /* The framework needs a moment before the node becomes usable. */
    sleep_ms(80);
    return fd;
}

JNIEXPORT void JNICALL
Java_com_vmharvest_agent_engine_UinputNative_close(JNIEnv *env, jclass clazz, jint fd) {
    (void) env;
    (void) clazz;
    if (fd < 0) return;
    ioctl(fd, UI_DEV_DESTROY);
    close(fd);
}

JNIEXPORT jboolean JNICALL
Java_com_vmharvest_agent_engine_UinputNative_tap(JNIEnv *env, jclass clazz,
                                                 jint fd, jint x, jint y) {
    (void) env;
    (void) clazz;
    if (fd < 0) return JNI_FALSE;
    if (touch_down(fd, x, y, 1) < 0) return JNI_FALSE;
    sleep_ms(40);
    if (touch_lift(fd) < 0) return JNI_FALSE;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_vmharvest_agent_engine_UinputNative_longPress(JNIEnv *env, jclass clazz,
                                                       jint fd, jint x, jint y,
                                                       jint durationMs) {
    (void) env;
    (void) clazz;
    if (fd < 0) return JNI_FALSE;
    if (touch_down(fd, x, y, 1) < 0) return JNI_FALSE;
    sleep_ms(durationMs);
    if (touch_lift(fd) < 0) return JNI_FALSE;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_vmharvest_agent_engine_UinputNative_swipe(JNIEnv *env, jclass clazz,
                                                   jint fd, jint x1, jint y1,
                                                   jint x2, jint y2, jint durationMs) {
    (void) env;
    (void) clazz;
    if (fd < 0) return JNI_FALSE;

    if (touch_down(fd, x1, y1, 1) < 0) return JNI_FALSE;

    /* At least 12 intermediate points, one every ~15ms, so the framework sees
     * a real drag rather than an instantaneous jump. */
    int steps = durationMs / 15;
    if (steps < 12) steps = 12;
    for (int i = 1; i <= steps; i++) {
        int x = x1 + (x2 - x1) * i / steps;
        int y = y1 + (y2 - y1) * i / steps;
        if (emit(fd, EV_ABS, ABS_MT_POSITION_X, x)) return JNI_FALSE;
        if (emit(fd, EV_ABS, ABS_MT_POSITION_Y, y)) return JNI_FALSE;
        if (emit(fd, EV_SYN, SYN_REPORT, 0)) return JNI_FALSE;
        sleep_ms(durationMs > 0 ? durationMs / steps : 15);
    }

    if (touch_lift(fd) < 0) return JNI_FALSE;
    return JNI_TRUE;
}
