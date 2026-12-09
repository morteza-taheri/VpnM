#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "../../patches/AndroidUtf8.h"

static void assert_round_trip(const char *utf8, const uint32_t *expected, size_t expected_count)
{
    uint32_t wide[32];
    char encoded[128];
    size_t wide_count = SoftEtherAndroidUtf8ToWide(wide, 32, utf8);
    size_t encoded_size;

    assert(wide_count == expected_count);
    assert(memcmp(wide, expected, expected_count * sizeof(uint32_t)) == 0);

    encoded_size = SoftEtherAndroidWideToUtf8(encoded, sizeof(encoded), wide);
    assert(encoded_size == strlen(utf8));
    assert(strcmp(encoded, utf8) == 0);
}

int main(void)
{
    static const uint32_t ascii[] = { 'V', 'p', 'n', 'M' };
    static const uint32_t latin[] = { 0x00E9 };
    static const uint32_t japanese[] = { 0x65E5, 0x672C };
    static const uint32_t supplementary[] = { 0x1F512 };
    static const char invalid_overlong[] = { (char)0xC0, (char)0xAF, '\0' };
    static const uint32_t replacements[] = { 0xFFFD, 0xFFFD };
    uint32_t wide[8];
    char encoded[16];
    char tiny[2];

    assert_round_trip("VpnM", ascii, sizeof(ascii) / sizeof(ascii[0]));
    assert_round_trip("\xC3\xA9", latin, sizeof(latin) / sizeof(latin[0]));
    assert_round_trip("\xE6\x97\xA5\xE6\x9C\xAC", japanese, sizeof(japanese) / sizeof(japanese[0]));
    assert_round_trip("\xF0\x9F\x94\x92", supplementary, sizeof(supplementary) / sizeof(supplementary[0]));

    assert(SoftEtherAndroidUtf8ToWide(wide, 8, invalid_overlong) == 2);
    assert(memcmp(wide, replacements, sizeof(replacements)) == 0);
    assert(SoftEtherAndroidWideToUtf8(encoded, sizeof(encoded), wide) == 6);
    assert(memcmp(encoded, "\xEF\xBF\xBD\xEF\xBF\xBD", 6) == 0);
    assert(encoded[6] == '\0');

    /* Truncation must never leave a partial multi-byte sequence. */
    wide[0] = 0x00E9;
    wide[1] = 0;
    assert(SoftEtherAndroidWideToUtf8(tiny, sizeof(tiny), wide) == 0);
    assert(tiny[0] == '\0');

    assert(SoftEtherAndroidUtf8ToWide(NULL, 0, "abc") == 3);
    assert(SoftEtherAndroidWideToUtf8(NULL, 0, ascii) == 4);
    assert(SoftEtherAndroidUtf8ToWide(wide, 0, "abc") == 0);
    assert(SoftEtherAndroidUtf8ToWide(wide, 8, NULL) == 0);
    assert(SoftEtherAndroidWideToUtf8(encoded, sizeof(encoded), NULL) == 0);

    puts("Android UTF-8 conversion tests passed.");
    return 0;
}
