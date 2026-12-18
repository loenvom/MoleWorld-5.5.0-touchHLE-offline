/*
 * [MoleWorld 诊断] 把 SDL 的 Android 日志同时追加到应用外部文件目录的 sdl_log.txt。
 * 这样用户不用 adb 也能拿到 logcat 里 SDL/SDL/APP 标签的日志。
 */
#ifndef SDL_moleworld_log_h_
#define SDL_moleworld_log_h_

#include <android/log.h>
#include <stdarg.h>
#include <stdio.h>

#ifdef __cplusplus
extern "C" {
#endif
extern void SDL_MoleWorldLogToFile(const char *tag, const char *message);
#ifdef __cplusplus
}
#endif

static inline int SDL_MoleAndroidLogPrint(int prio, const char *tag, const char *fmt, ...)
{
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    SDL_MoleWorldLogToFile(tag, buf);
    return __android_log_write(prio, tag, buf);
}

/* 注意：必须在包含 <android/log.h> 之后定义，避免改到它的声明。 */
#define __android_log_print(prio, tag, ...) SDL_MoleAndroidLogPrint((prio), (tag), __VA_ARGS__)

#endif /* SDL_moleworld_log_h_ */
