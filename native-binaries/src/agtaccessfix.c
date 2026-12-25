/*
 * libagtaccessfix: faccessat road for musl programs inside the
 * Android app sandbox, armeabi-v7a only.
 *
 * Why this exists, measured on the Infinix armv7 shell in
 * 1.7.44: bash started, builtins answered, and the first
 * external command (ls) killed the whole shell. The keeper
 * then read EIO from the pty master because the slave side
 * had closed, and restarted a fresh prompt.
 *
 * The chain: bash checks every PATH candidate with
 * faccessat(AT_FDCWD, path, X_OK, AT_EACCESS). Alpine musl
 * faccessat with any flag set first probes the faccessat2
 * syscall (arm 439) and only falls back when the kernel
 * returns ENOSYS. Android app seccomp does not allow
 * faccessat2 on the policy this phone carries, and seccomp
 * refusal is SIGSYS, not an ENOSYS return, so musl never
 * reaches its fallback and bash dies during PATH lookup,
 * before fork, before ls prints anything. Builtins and the
 * AGT_LINUX_OK probe never search PATH, so they looked
 * healthy. The arm64 Redmi shell is bionic bash, whose
 * faccessat wrapper issues the plain faccessat syscall, so
 * it never met this.
 *
 * The fix: every armv7 shim execs the musl loader with
 * --preload libagtaccessfix.so, so this file answers
 * faccessat, access, eaccess and euidaccess inside musl
 * processes by issuing the plain faccessat syscall (arm
 * 334), which Android app seccomp allows. AT_EACCESS and
 * AT_SYMLINK_NOFOLLOW are accepted and the plain syscall
 * decides: inside the app sandbox real and effective ids
 * are the same and no setuid binary stands in the prefix,
 * so the effective check and the real check agree. A
 * nofollow check follows the link instead, the one
 * semantic this road gives up, and no shell PATH lookup
 * asks for it. Unknown flags still fail EINVAL, matching
 * musl. LD_PRELOAD is never set, so bionic children such
 * as the /system/bin/sh shim interpreter stay clean.
 *
 * Freestanding on purpose: no libc headers, no DT_NEEDED,
 * only __errno_location left undefined for musl to resolve
 * from its own libc in the global scope.
 */

#define AGT_SYS_FACCESSAT 334
#define AGT_AT_FDCWD (-100)
#define AGT_AT_SYMLINK_NOFOLLOW 0x100
#define AGT_AT_EACCESS 0x200
#define AGT_EINVAL 22

extern int *__errno_location(void);

static long agt_syscall3(long number, long a, long b, long c)
{
#if defined(__arm__)
    register long r0 __asm__("r0") = a;
    register long r1 __asm__("r1") = b;
    register long r2 __asm__("r2") = c;
    register long r7 __asm__("r7") = number;
    __asm__ volatile("svc 0"
                     : "+r"(r0)
                     : "r"(r1), "r"(r2), "r"(r7)
                     : "memory");
    return r0;
#else
    (void)number; (void)a; (void)b; (void)c;
    return -AGT_EINVAL;
#endif
}

static int agt_ret(long result)
{
    if (result < 0 && result >= -4095) {
        *__errno_location() = (int)-result;
        return -1;
    }
    return (int)result;
}

int faccessat(int dirfd, const char *path, int mode, int flags)
{
    if (flags & ~(AGT_AT_EACCESS | AGT_AT_SYMLINK_NOFOLLOW)) {
        *__errno_location() = AGT_EINVAL;
        return -1;
    }
    return agt_ret(agt_syscall3(AGT_SYS_FACCESSAT, dirfd,
                                 (long)path, mode));
}

int access(const char *path, int mode)
{
    return faccessat(AGT_AT_FDCWD, path, mode, 0);
}

int euidaccess(const char *path, int mode)
{
    return faccessat(AGT_AT_FDCWD, path, mode, AGT_AT_EACCESS);
}

int eaccess(const char *path, int mode)
{
    return faccessat(AGT_AT_FDCWD, path, mode, AGT_AT_EACCESS);
}
