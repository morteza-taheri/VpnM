#ifndef VPNM_VLAN_ANDROID_PACKET_PUMP_H
#define VPNM_VLAN_ANDROID_PACKET_PUMP_H

/* Internal, production-shared IPC-to-TUN pending-BLOCK state machine. */
#include <errno.h>
#include <stddef.h>

typedef struct VpnmPacketPumpState
{
	void *pending;
	size_t offset;
} VpnmPacketPumpState;

typedef struct VpnmPacketPumpOps
{
	void *(*dequeue_ipv4)(void *context);
	void *(*dequeue_ipv6)(void *context);
	size_t (*block_size)(void *context, void *block);
	const unsigned char *(*block_data)(void *context, void *block);
	void (*release_block)(void *context, void *block);
	long (*write_tun)(void *context, int fd, const unsigned char *data, size_t size);
} VpnmPacketPumpOps;

typedef enum VpnmPacketPumpResult
{
	VPNM_PACKET_PUMP_EMPTY = 0,
	VPNM_PACKET_PUMP_BLOCKED,
	VPNM_PACKET_PUMP_FATAL,
	VPNM_PACKET_PUMP_DETACHED
} VpnmPacketPumpResult;

/*
 * Drain queued IPC frames exactly as the original Android loop did:
 * IPv4 preference, zero-sized BLOCK disposal, partial-write offset retention,
 * EAGAIN stop, EINTR retry. The caller retains responsibility for invoking
 * this at the same scheduling point as the original loop.
 */
static inline VpnmPacketPumpResult VpnmPacketPumpDrain(
	VpnmPacketPumpState *state, const VpnmPacketPumpOps *ops,
	void *context, int fd, int ipv6_enabled)
{
	if (state == NULL || ops == NULL || ops->dequeue_ipv4 == NULL ||
		ops->block_size == NULL || ops->block_data == NULL ||
		ops->release_block == NULL || ops->write_tun == NULL)
	{
		return VPNM_PACKET_PUMP_FATAL;
	}

	if (fd < 0)
	{
		if (state->pending != NULL)
		{
			ops->release_block(context, state->pending);
			state->pending = NULL;
		}
		state->offset = 0;
		return VPNM_PACKET_PUMP_DETACHED;
	}

	for (;;)
	{
		size_t block_size;
		long written;

		if (state->pending == NULL)
		{
			state->pending = ops->dequeue_ipv4(context);
			if (state->pending == NULL && ipv6_enabled && ops->dequeue_ipv6 != NULL)
			{
				state->pending = ops->dequeue_ipv6(context);
			}
			state->offset = 0;
			if (state->pending == NULL)
			{
				return VPNM_PACKET_PUMP_EMPTY;
			}
		}

		block_size = ops->block_size(context, state->pending);
		if (block_size == 0)
		{
			ops->release_block(context, state->pending);
			state->pending = NULL;
			state->offset = 0;
			continue;
		}

		if (state->offset >= block_size)
		{
			/* Defensive invariant guard; do not form an out-of-bounds pointer. */
			return VPNM_PACKET_PUMP_FATAL;
		}

		written = ops->write_tun(context, fd,
			ops->block_data(context, state->pending) + state->offset,
			block_size - state->offset);

		if (written > 0)
		{
			state->offset += (size_t)written;
			if (state->offset >= block_size)
			{
				ops->release_block(context, state->pending);
				state->pending = NULL;
				state->offset = 0;
			}
			continue;
		}

		if (written < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
		{
			return VPNM_PACKET_PUMP_BLOCKED;
		}
		if (written < 0 && errno == EINTR)
		{
			continue;
		}
		return VPNM_PACKET_PUMP_FATAL;
	}
}

#endif
