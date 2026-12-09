#ifndef SOFTETHER_ENGINE_ANDROID_UTF8_H
#define SOFTETHER_ENGINE_ANDROID_UTF8_H

#include <stddef.h>
#include <stdint.h>
#include <string.h>

/*
 * Android's wchar_t is a 32-bit Unicode code point. Keep this conversion
 * independent of Bionic iconv(), which is only available from API 28.
 * Invalid UTF-8 and invalid Unicode scalar values are replaced with U+FFFD.
 */

static size_t SoftEtherAndroidUtf8ToWide(uint32_t *dst, size_t dst_count, const char *src)
{
    size_t i = 0;
    size_t out = 0;

    if (src == NULL)
    {
        return 0;
    }

    while (src[i] != '\0')
    {
        const uint8_t b0 = (uint8_t)src[i];
        uint32_t cp = 0xFFFD;
        size_t consumed = 1;

        if (b0 < 0x80)
        {
            cp = b0;
        }
        else if (b0 >= 0xC2 && b0 <= 0xDF &&
                 src[i + 1] != '\0' &&
                 (((uint8_t)src[i + 1] & 0xC0) == 0x80))
        {
            cp = ((uint32_t)(b0 & 0x1F) << 6) |
                 ((uint32_t)((uint8_t)src[i + 1] & 0x3F));
            consumed = 2;
        }
        else if (b0 >= 0xE0 && b0 <= 0xEF &&
                 src[i + 1] != '\0' && src[i + 2] != '\0')
        {
            const uint8_t b1 = (uint8_t)src[i + 1];
            const uint8_t b2 = (uint8_t)src[i + 2];

            if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 &&
                !(b0 == 0xE0 && b1 < 0xA0) &&
                !(b0 == 0xED && b1 >= 0xA0))
            {
                cp = ((uint32_t)(b0 & 0x0F) << 12) |
                     ((uint32_t)(b1 & 0x3F) << 6) |
                     ((uint32_t)(b2 & 0x3F));
                consumed = 3;
            }
        }
        else if (b0 >= 0xF0 && b0 <= 0xF4 &&
                 src[i + 1] != '\0' && src[i + 2] != '\0' &&
                 src[i + 3] != '\0')
        {
            const uint8_t b1 = (uint8_t)src[i + 1];
            const uint8_t b2 = (uint8_t)src[i + 2];
            const uint8_t b3 = (uint8_t)src[i + 3];

            if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 &&
                (b3 & 0xC0) == 0x80 &&
                !(b0 == 0xF0 && b1 < 0x90) &&
                !(b0 == 0xF4 && b1 > 0x8F))
            {
                cp = ((uint32_t)(b0 & 0x07) << 18) |
                     ((uint32_t)(b1 & 0x3F) << 12) |
                     ((uint32_t)(b2 & 0x3F) << 6) |
                     ((uint32_t)(b3 & 0x3F));
                consumed = 4;
            }
        }

        if (dst != NULL)
        {
            if (dst_count == 0 || out >= dst_count - 1)
            {
                break;
            }
            dst[out] = cp;
        }

        out++;
        i += consumed;
    }

    if (dst != NULL && dst_count > 0)
    {
        dst[out] = 0;
    }

    return out;
}

static size_t SoftEtherAndroidWideToUtf8(char *dst, size_t dst_size, const uint32_t *src)
{
    size_t i = 0;
    size_t out = 0;

    if (src == NULL)
    {
        return 0;
    }

    while (src[i] != 0)
    {
        uint32_t cp = src[i];
        uint8_t encoded[4];
        size_t encoded_size;

        if (cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF))
        {
            cp = 0xFFFD;
        }

        if (cp <= 0x7F)
        {
            encoded[0] = (uint8_t)cp;
            encoded_size = 1;
        }
        else if (cp <= 0x7FF)
        {
            encoded[0] = (uint8_t)(0xC0 | (cp >> 6));
            encoded[1] = (uint8_t)(0x80 | (cp & 0x3F));
            encoded_size = 2;
        }
        else if (cp <= 0xFFFF)
        {
            encoded[0] = (uint8_t)(0xE0 | (cp >> 12));
            encoded[1] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
            encoded[2] = (uint8_t)(0x80 | (cp & 0x3F));
            encoded_size = 3;
        }
        else
        {
            encoded[0] = (uint8_t)(0xF0 | (cp >> 18));
            encoded[1] = (uint8_t)(0x80 | ((cp >> 12) & 0x3F));
            encoded[2] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
            encoded[3] = (uint8_t)(0x80 | (cp & 0x3F));
            encoded_size = 4;
        }

        if (dst != NULL)
        {
            if (dst_size == 0 || out >= dst_size ||
                encoded_size >= dst_size - out)
            {
                break;
            }
            memcpy(dst + out, encoded, encoded_size);
        }

        out += encoded_size;
        i++;
    }

    if (dst != NULL && dst_size > 0)
    {
        dst[out] = '\0';
    }

    return out;
}

#endif /* SOFTETHER_ENGINE_ANDROID_UTF8_H */
