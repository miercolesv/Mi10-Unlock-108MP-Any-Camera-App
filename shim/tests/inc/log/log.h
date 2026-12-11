#pragma once
#include <stdio.h>
#define ALOGE(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#define ALOGW ALOGE
#define ALOGV(...) ((void)0)
#define ALOGD(...) ((void)0)
#define ALOGI ALOGE
#define android_errorWriteLog(a,b) ((void)0)
#define LOG_ALWAYS_FATAL(...) abort()
