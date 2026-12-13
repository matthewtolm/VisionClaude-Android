// Test-only stand-ins for liblog/libandroid, linked into the *static* vc-bergamot-smoke binary so it can run under
// qemu-aarch64 user mode (Android ships these libraries only as shared objects). Never linked into libvc_bergamot.so.
#include <stdarg.h>
#include <stdio.h>

int __android_log_write(int prio, const char *tag, const char *text) {
  (void)prio;
  return fprintf(stderr, "%s: %s\n", tag ? tag : "", text ? text : "");
}

int __android_log_vprint(int prio, const char *tag, const char *fmt, va_list ap) {
  (void)prio;
  fprintf(stderr, "%s: ", tag ? tag : "");
  int n = vfprintf(stderr, fmt, ap);
  fputc('\n', stderr);
  return n;
}

int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  int n = __android_log_vprint(prio, tag, fmt, ap);
  va_end(ap);
  return n;
}

void __android_log_assert(const char *cond, const char *tag, const char *fmt, ...) {
  (void)fmt;
  fprintf(stderr, "%s: assertion failed: %s\n", tag ? tag : "", cond ? cond : "");
  __builtin_trap();
}
