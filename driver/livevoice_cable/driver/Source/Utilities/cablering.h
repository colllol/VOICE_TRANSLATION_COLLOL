/*++

LiveVoice Virtual Cables: the ring buffer between the two halves of a cable.

What an app or LiveVoice plays into "LiveVoice A Input" is pushed into ring A
by the render stream; the capture stream of "LiveVoice A" pulls it out again.
Ring B works the same way for "LiveVoice B Input" -> "LiveVoice B".

Derived from Splitter (MIT, (c) BananaSplit authors); itself derived from
Microsoft's SimpleAudioSample (MS-PL; see LICENSE-MS-PL.txt).
--*/

#ifndef _LIVEVOICE_CABLERING_H_
#define _LIVEVOICE_CABLERING_H_

// Needs the kernel headers (definitions.h) included first.
#include "cablerule.h"

// Allocate the rings (PASSIVE_LEVEL, DriverEntry) and free them
// (DriverUnload). Free is safe if Init failed or never ran.
_IRQL_requires_(PASSIVE_LEVEL)
NTSTATUS CableRingsInit();

_IRQL_requires_(PASSIVE_LEVEL)
VOID CableRingsFree();

// Append Frames interleaved stereo frames to cable Cable's ring.
_IRQL_requires_max_(DISPATCH_LEVEL)
VOID CableRingPush(_In_ ULONG Cable, _In_reads_(Frames * CABLE_RING_CHANNELS) const FLOAT* Samples, _In_ ULONG Frames);

// Take Frames frames out of cable Cable's ring; silence where there is none.
// Rest is how many more frames the same transfer pulls right after these
// (CableCursorTake keeps the margin for all of them).
_IRQL_requires_max_(DISPATCH_LEVEL)
VOID CableRingPull(_In_ ULONG Cable, _Out_writes_(Frames * CABLE_RING_CHANNELS) FLOAT* Samples, _In_ ULONG Frames, _In_ ULONG Rest);

// The capture stream dropped Frames frames unread (after a stall): move the
// read position past them, without copying.
_IRQL_requires_max_(DISPATCH_LEVEL)
VOID CableRingSkip(_In_ ULONG Cable, _In_ ULONGLONG Frames);

// A capture stream starts: begin again behind the writer's current position.
_IRQL_requires_max_(DISPATCH_LEVEL)
VOID CableRingResetReader(_In_ ULONG Cable);

#endif // _LIVEVOICE_CABLERING_H_
