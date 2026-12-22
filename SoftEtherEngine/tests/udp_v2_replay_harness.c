/*
 * Deterministic characterization harness for the pinned upstream Cedar UDP V2
 * receive parser. This calls UdpAccelProcessRecvPacket() from the real libcedar;
 * it does not reimplement or mock the parser.
 *
 * Current expected behavior: an authenticated byte-identical datagram replayed
 * inside the 30-second tick window is accepted and delivered twice. This test
 * records a known replay-hardening gap; it is not a security acceptance claim.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <netinet/in.h>

#include "Mayaqua/Mayaqua.h"
#include "Mayaqua/FileIO.h"
#include "Mayaqua/Encrypt.h"
#include "Cedar/UdpAccel.h"
#include "Cedar/Connection.h"

#define TEST_KEY_SIZE 32
#define TEST_PACKET_CAPACITY 2048
#define TEST_COOKIE 0x13572468U
#define TEST_NOW 1000000ULL

static const UCHAR test_key[TEST_KEY_SIZE] = {
    0x10,0x21,0x32,0x43,0x54,0x65,0x76,0x87,
    0x98,0xa9,0xba,0xcb,0xdc,0xed,0xfe,0x0f,
    0x11,0x22,0x33,0x44,0x55,0x66,0x77,0x88,
    0x99,0xaa,0xbb,0xcc,0xdd,0xee,0xff,0x00
};

static void fail(const char *message)
{
    fprintf(stderr, "FAIL: %s\n", message);
    exit(1);
}

static void require_true(bool condition, const char *message)
{
    if (!condition) fail(message);
}

static void put_be16(UCHAR *out, UINT value)
{
    out[0] = (UCHAR)((value >> 8) & 0xff);
    out[1] = (UCHAR)(value & 0xff);
}

static void put_be32(UCHAR *out, UINT value)
{
    out[0] = (UCHAR)((value >> 24) & 0xff);
    out[1] = (UCHAR)((value >> 16) & 0xff);
    out[2] = (UCHAR)((value >> 8) & 0xff);
    out[3] = (UCHAR)(value & 0xff);
}

static void put_be64(UCHAR *out, UINT64 value)
{
    int i;
    for (i = 0; i < 8; ++i)
    {
        out[i] = (UCHAR)((value >> (56 - (i * 8))) & 0xff);
    }
}

/* Build one real V2 wire-format datagram using the same Mayaqua AEAD helper. */
static UINT make_packet(
    UCHAR *packet,
    UINT capacity,
    UINT cookie,
    UINT64 my_tick,
    UINT64 your_tick,
    const UCHAR *payload,
    UINT payload_size,
    UINT declared_inner_size,
    UCHAR iv_seed)
{
    UCHAR body[TEST_PACKET_CAPACITY];
    UINT body_size = 4 + 8 + 8 + 2 + 1 + payload_size;
    CIPHER *cipher;
    UINT result;
    UINT i;

    if (packet == NULL || payload == NULL ||
        body_size + UDP_ACCELERATION_PACKET_IV_SIZE_V2 +
        UDP_ACCELERATION_PACKET_MAC_SIZE_V2 > capacity ||
        body_size > sizeof(body))
    {
        return 0;
    }

    put_be32(body, cookie);
    put_be64(body + 4, my_tick);
    put_be64(body + 12, your_tick);
    put_be16(body + 20, declared_inner_size);
    body[22] = 0; /* uncompressed */
    memcpy(body + 23, payload, payload_size);

    for (i = 0; i < UDP_ACCELERATION_PACKET_IV_SIZE_V2; ++i)
    {
        packet[i] = (UCHAR)(iv_seed + (i * 13));
    }
    memcpy(packet + UDP_ACCELERATION_PACKET_IV_SIZE_V2, body, body_size);

    cipher = NewCipher("ChaCha20-Poly1305");
    if (cipher == NULL) return 0;
    SetCipherKey(cipher, (void *)test_key, true);

    result = CipherProcessAead(
        cipher,
        packet,
        packet + UDP_ACCELERATION_PACKET_IV_SIZE_V2 + body_size,
        UDP_ACCELERATION_PACKET_MAC_SIZE_V2,
        packet + UDP_ACCELERATION_PACKET_IV_SIZE_V2,
        packet + UDP_ACCELERATION_PACKET_IV_SIZE_V2,
        body_size,
        NULL,
        0);
    FreeCipher(cipher);

    if (result == 0) return 0;
    return UDP_ACCELERATION_PACKET_IV_SIZE_V2 + body_size +
        UDP_ACCELERATION_PACKET_MAC_SIZE_V2;
}

static void init_receiver(UDP_ACCEL *receiver)
{
    memset(receiver, 0, sizeof(*receiver));
    receiver->Version = 2;
    receiver->PlainTextMode = false;
    receiver->ReadRawFlagMode = false;
    receiver->MyCookie = TEST_COOKIE;
    receiver->Now = TEST_NOW;
    receiver->CipherDecrypt = NewCipher("ChaCha20-Poly1305");
    require_true(receiver->CipherDecrypt != NULL, "NewCipher(ChaCha20-Poly1305) failed");
    SetCipherKey(receiver->CipherDecrypt, (void *)test_key, false);
}

static void free_receiver(UDP_ACCEL *receiver)
{
    if (receiver->CipherDecrypt != NULL)
    {
        FreeCipher(receiver->CipherDecrypt);
        receiver->CipherDecrypt = NULL;
    }
}

static BLOCK *deliver(UDP_ACCEL *receiver, const UCHAR *wire, UINT wire_size)
{
    UCHAR copy[TEST_PACKET_CAPACITY];
    IP source_ip;

    require_true(wire_size <= sizeof(copy), "test datagram exceeds local buffer");
    memcpy(copy, wire, wire_size);
    memset(&source_ip, 0, sizeof(source_ip));

    return UdpAccelProcessRecvPacket(receiver, copy, wire_size, &source_ip, 45000);
}

static void expect_payload(BLOCK *block, const UCHAR *payload, UINT payload_size)
{
    require_true(block != NULL, "expected a valid V2 packet to be delivered");
    require_true(block->Size == payload_size, "delivered payload size mismatch");
    require_true(memcmp(block->Buf, payload, payload_size) == 0, "delivered payload bytes mismatch");
    FreeBlock(block);
}

static void test_authenticated_duplicate_is_delivered_twice(void)
{
    static const UCHAR payload[] = {0x45,0x00,0x00,0x14,0x12,0x34,0x56,0x78};
    UCHAR wire[TEST_PACKET_CAPACITY];
    UINT wire_size;
    UDP_ACCEL receiver;
    BLOCK *first;
    BLOCK *second;

    wire_size = make_packet(wire, sizeof(wire), TEST_COOKIE,
        990000, 989900, payload, sizeof(payload), sizeof(payload), 0x31);
    require_true(wire_size != 0, "could not construct duplicate test datagram");

    init_receiver(&receiver);
    first = deliver(&receiver, wire, wire_size);
    second = deliver(&receiver, wire, wire_size);

    expect_payload(first, payload, sizeof(payload));
    expect_payload(second, payload, sizeof(payload));
    free_receiver(&receiver);

    puts("KNOWN_REPLAY_BEHAVIOR: identical authenticated V2 datagram delivered twice");
}

static void test_replay_age_tracks_peer_tick_watermark_not_local_wall_clock(void)
{
    static const UCHAR payload[] = {0x45,0x00,0x00,0x14,0x12,0x34};
    UCHAR old_wire[TEST_PACKET_CAPACITY];
    UCHAR newer_wire[TEST_PACKET_CAPACITY];
    UINT old_size, newer_size;
    UDP_ACCEL receiver;
    BLOCK *block;

    old_size = make_packet(old_wire, sizeof(old_wire), TEST_COOKIE,
        990000, 989900, payload, sizeof(payload), sizeof(payload), 0x35);
    newer_size = make_packet(newer_wire, sizeof(newer_wire), TEST_COOKIE,
        1020000, 1019900, payload, sizeof(payload), sizeof(payload), 0x36);
    require_true(old_size != 0 && newer_size != 0, "could not construct replay-age datagrams");

    init_receiver(&receiver);
    block = deliver(&receiver, old_wire, old_size);
    expect_payload(block, payload, sizeof(payload));

    /* Advancing local time alone does not advance the peer-tick replay watermark. */
    receiver.Now += 60000;
    block = deliver(&receiver, old_wire, old_size);
    expect_payload(block, payload, sizeof(payload));

    /* A fresh peer tick advances the watermark; the old datagram then hits the 30 s boundary. */
    block = deliver(&receiver, newer_wire, newer_size);
    expect_payload(block, payload, sizeof(payload));
    block = deliver(&receiver, old_wire, old_size);
    require_true(block == NULL, "old datagram was not rejected after peer-tick watermark advanced");

    free_receiver(&receiver);
    puts("PASS: UDP V2 replay age follows peer-tick watermark, not local wall-clock expiry");
}

static void test_duplicate_zero_length_keepalive_repeats_receive_state_effects(void)
{
    static const UCHAR empty_payload[] = {0};
    UCHAR wire[TEST_PACKET_CAPACITY];
    UINT wire_size;
    UDP_ACCEL receiver;
    BLOCK *block;
    UINT64 first_receive_tick;

    wire_size = make_packet(wire, sizeof(wire), TEST_COOKIE,
        990000, 989900, empty_payload, 0, 0, 0x37);
    require_true(wire_size != 0, "could not construct zero-length keepalive");

    init_receiver(&receiver);
    block = deliver(&receiver, wire, wire_size);
    require_true(block == NULL, "zero-length keepalive unexpectedly produced a data block");
    require_true(receiver.LastRecvYourTick == 990000, "first keepalive did not advance peer tick");
    require_true(receiver.LastRecvMyTick == 989900, "first keepalive did not record echoed local tick");
    first_receive_tick = receiver.LastRecvTick;
    require_true(first_receive_tick == receiver.Now, "first keepalive did not refresh receive state");

    receiver.Now += 1000;
    block = deliver(&receiver, wire, wire_size);
    require_true(block == NULL, "duplicate zero-length keepalive unexpectedly produced a data block");
    require_true(receiver.LastRecvTick == receiver.Now,
        "duplicate keepalive did not repeat receive-state refresh (replay was not filtered)");

    free_receiver(&receiver);
    puts("KNOWN_REPLAY_SIDE_EFFECT: duplicate authenticated zero-length keepalive refreshed receive state");
}

static void test_tick_window_strict_boundary(void)
{
    static const UCHAR payload[] = {0x45,0x00,0x00,0x14};
    UCHAR wire[TEST_PACKET_CAPACITY];
    UINT wire_size;
    UDP_ACCEL receiver;
    BLOCK *block;

    init_receiver(&receiver);
    receiver.LastRecvYourTick = 100000;
    wire_size = make_packet(wire, sizeof(wire), TEST_COOKIE,
        70001, 99999, payload, sizeof(payload), sizeof(payload), 0x41);
    require_true(wire_size != 0, "could not construct inside-window datagram");
    block = deliver(&receiver, wire, wire_size);
    expect_payload(block, payload, sizeof(payload));
    free_receiver(&receiver);

    init_receiver(&receiver);
    receiver.LastRecvYourTick = 100000;
    wire_size = make_packet(wire, sizeof(wire), TEST_COOKIE,
        70000, 99999, payload, sizeof(payload), sizeof(payload), 0x42);
    require_true(wire_size != 0, "could not construct boundary datagram");
    block = deliver(&receiver, wire, wire_size);
    require_true(block == NULL, "packet exactly 30000 ms old was not rejected");
    free_receiver(&receiver);

    puts("PASS: UDP V2 stale-tick comparison rejects at the exact 30000 ms boundary");
}

static void test_reordered_packets_are_independently_authenticated(void)
{
    static const UCHAR payload_a[] = {0xaa,0xbb,0xcc};
    static const UCHAR payload_b[] = {0x11,0x22,0x33,0x44};
    UCHAR packet_a[TEST_PACKET_CAPACITY];
    UCHAR packet_b[TEST_PACKET_CAPACITY];
    UINT size_a, size_b;
    UDP_ACCEL receiver;
    BLOCK *block;

    size_a = make_packet(packet_a, sizeof(packet_a), TEST_COOKIE,
        990000, 989990, payload_a, sizeof(payload_a), sizeof(payload_a), 0x51);
    size_b = make_packet(packet_b, sizeof(packet_b), TEST_COOKIE,
        990005, 989995, payload_b, sizeof(payload_b), sizeof(payload_b), 0x61);
    require_true(size_a != 0 && size_b != 0, "could not construct reordered datagrams");

    init_receiver(&receiver);
    block = deliver(&receiver, packet_b, size_b);
    expect_payload(block, payload_b, sizeof(payload_b));
    block = deliver(&receiver, packet_a, size_a);
    expect_payload(block, payload_a, sizeof(payload_a));
    free_receiver(&receiver);

    puts("PASS: valid V2 packets remain independently decryptable when delivered out of order");
}

static void test_authentication_and_structure_rejections(void)
{
    static const UCHAR payload[] = {0xde,0xad,0xbe,0xef,0x01};
    UCHAR original[TEST_PACKET_CAPACITY];
    UCHAR damaged[TEST_PACKET_CAPACITY];
    UINT wire_size;
    UDP_ACCEL receiver;
    BLOCK *block;

    wire_size = make_packet(original, sizeof(original), TEST_COOKIE,
        990000, 989900, payload, sizeof(payload), sizeof(payload), 0x71);
    require_true(wire_size != 0, "could not construct authentication test datagram");

    init_receiver(&receiver);
    memcpy(damaged, original, wire_size);
    damaged[0] ^= 0x80; /* IV corruption */
    block = deliver(&receiver, damaged, wire_size);
    require_true(block == NULL, "corrupted IV unexpectedly authenticated");

    memcpy(damaged, original, wire_size);
    damaged[UDP_ACCELERATION_PACKET_IV_SIZE_V2 + 1] ^= 0x01; /* ciphertext corruption */
    block = deliver(&receiver, damaged, wire_size);
    require_true(block == NULL, "corrupted ciphertext unexpectedly authenticated");

    memcpy(damaged, original, wire_size);
    damaged[wire_size - 1] ^= 0x01; /* tag corruption */
    block = deliver(&receiver, damaged, wire_size);
    require_true(block == NULL, "corrupted AEAD tag unexpectedly authenticated");

    block = deliver(&receiver, original, UDP_ACCELERATION_PACKET_IV_SIZE_V2 +
        UDP_ACCELERATION_PACKET_MAC_SIZE_V2 - 1);
    require_true(block == NULL, "truncated V2 datagram unexpectedly authenticated");
    free_receiver(&receiver);

    wire_size = make_packet(original, sizeof(original), TEST_COOKIE + 1,
        990000, 989900, payload, sizeof(payload), sizeof(payload), 0x72);
    require_true(wire_size != 0, "could not construct wrong-cookie datagram");
    init_receiver(&receiver);
    block = deliver(&receiver, original, wire_size);
    require_true(block == NULL, "authenticated datagram with wrong cookie was accepted");
    free_receiver(&receiver);

    wire_size = make_packet(original, sizeof(original), TEST_COOKIE,
        990000, 989900, payload, sizeof(payload), sizeof(payload) + 10, 0x73);
    require_true(wire_size != 0, "could not construct malformed inner-length datagram");
    init_receiver(&receiver);
    block = deliver(&receiver, original, wire_size);
    require_true(block == NULL, "inner length larger than authenticated payload was accepted");
    free_receiver(&receiver);

    puts("PASS: IV, ciphertext, tag, truncation, cookie, and inner-length failures are rejected");
}

int main(int argc, char **argv)
{
    require_true(argc == 2, "usage: udp_v2_replay_harness <hamcore.se2 path>");
    SetHamcorePath(argv[1]);
    InitMayaqua(false, false, 1, argv);

    test_authenticated_duplicate_is_delivered_twice();
    test_replay_age_tracks_peer_tick_watermark_not_local_wall_clock();
    test_duplicate_zero_length_keepalive_repeats_receive_state_effects();
    test_tick_window_strict_boundary();
    test_reordered_packets_are_independently_authenticated();
    test_authentication_and_structure_rejections();

    FreeMayaqua();
    puts("UDP V2 parser harness: PASS (replay acceptance is reported as a known gap)");
    return 0;
}
