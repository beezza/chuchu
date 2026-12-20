/*
 * Hand-written config.h for compiling talloc.c on its own against Android's bionic.
 *
 * talloc normally generates this with waf, which cannot cross-compile for Android
 * without a full answers file. Only talloc.c is built (PRoot needs nothing else from
 * the samba tree), so this only has to describe what bionic provides for the macros
 * that lib/replace/replace.h and talloc.c test. Anything left undefined makes
 * replace.h declare a rep_* fallback; talloc.c only calls rep_memset_s, which
 * talloc_compat.c supplies because bionic has no memset_s.
 */
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 4
#define TALLOC_BUILD_VERSION_RELEASE 4

#define HAVE_STDBOOL_H 1
#define HAVE_BOOL 1
#define HAVE_STDINT_H 1
#define HAVE_INTTYPES_H 1
#define HAVE_STRING_H 1
#define HAVE_STRINGS_H 1
#define HAVE_UNISTD_H 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_STDDEF_H 1
#define HAVE_LIMITS_H 1
#define HAVE_SYS_PARAM_H 1
#define HAVE_SYS_AUXV_H 1
#define HAVE_DLFCN_H 1
#define HAVE_GETAUXVAL 1
#define HAVE_INTPTR_T 1
#define HAVE_UINTPTR_T 1
#define HAVE_PTRDIFF_T 1
#define HAVE_VA_COPY 1
#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
#define HAVE_DESTRUCTOR_ATTRIBUTE 1
#define HAVE_SIG_ATOMIC_T_TYPE 1
#define HAVE_SOCKLEN_T 1
#define HAVE_ERRNO_DECL 1
#define HAVE_USLEEP 1

#define HAVE_STRNLEN 1
#define HAVE_STRNDUP 1
#define HAVE_STRDUP 1
#define HAVE_VASPRINTF 1
#define HAVE_ASPRINTF 1
#define HAVE_SNPRINTF 1
#define HAVE_VSNPRINTF 1
#define HAVE_C99_VSNPRINTF 1
#define HAVE_MEMMOVE 1
#define HAVE_MEMMEM 1
#define HAVE_STRERROR_R 1
#define HAVE_STRTOLL 1
#define HAVE_STRTOULL 1
#define HAVE_SETENV 1
#define HAVE_UNSETENV 1
#define HAVE_MKDTEMP 1
#define HAVE_SECURE_MKSTEMP 1
#define HAVE_PREAD 1
#define HAVE_PWRITE 1
#define HAVE_STRSEP 1
#define HAVE_STRTOK_R 1
#define HAVE_STRCASESTR 1
#define HAVE_STRSIGNAL 1
#define HAVE_DLOPEN 1
#define HAVE_DLSYM 1
#define HAVE_DLERROR 1
#define HAVE_DLCLOSE 1
#define HAVE_INET_PTON 1
#define HAVE_INET_NTOP 1
#define HAVE_INET_ATON 1
#define HAVE_TIMEGM 1
#define HAVE_GETADDRINFO 1
#define HAVE_GETNAMEINFO 1
#define HAVE_FREEADDRINFO 1
#define HAVE_GAI_STRERROR 1
#define HAVE_STRUCT_ADDRINFO 1
#define HAVE_STRUCT_SOCKADDR_STORAGE 1
#define HAVE_GETIFADDRS 1
#define HAVE_FREEIFADDRS 1
#define HAVE_POLL 1
#define HAVE_SOCKETPAIR 1
#define HAVE_STRPTIME 1
#define HAVE_SETEUID 1
#define HAVE_SETEGID 1
#define HAVE_SETRESUID 1
#define HAVE_SETRESGID 1
#define HAVE_GETPAGESIZE 1
#define HAVE_FDATASYNC 1
#define HAVE_DECL_FDATASYNC 1
#define HAVE_GETPGRP 1
#define HAVE_CLOCK_GETTIME 1

#define _PUBLIC_ __attribute__((visibility("default")))
#define _PRIVATE_ __attribute__((visibility("hidden")))
