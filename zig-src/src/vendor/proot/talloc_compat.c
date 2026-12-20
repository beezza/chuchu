/*
 * The one libreplace function talloc.c needs on Android.
 *
 * talloc zeroes freshly grown arrays with memset_s so the compiler cannot drop the
 * store; bionic has no memset_s, so replace.h renames the call to rep_memset_s. The
 * volatile pointer keeps the same "do not optimise away" guarantee.
 */
#include <stddef.h>
#include <errno.h>

int rep_memset_s(void *dest, size_t destsz, int ch, size_t count)
{
	volatile unsigned char *p = dest;

	if (dest == NULL)
		return EINVAL;
	if (count > destsz)
		count = destsz;
	while (count-- > 0)
		*p++ = (unsigned char)ch;
	return 0;
}
