/*++

LiveVoice Virtual Cables: the four endpoints (two cables, a render and a
capture half each): bus A for LiveVoice's translated voice into the chosen
app, bus B for the app's voice into LiveVoice.

Derived from Splitter (MIT, (c) LudaLunizz / BananaSplit authors) and
minipairs.h of Microsoft's SimpleAudioSample (MS-PL; see LICENSE-MS-PL.txt).

The names below (L"TopologyRender1" ...) must match the KSNAME_* strings in
LiveVoice.inx.
--*/

#ifndef _SIMPLEAUDIOSAMPLE_MINIPAIRS_H_
#define _SIMPLEAUDIOSAMPLE_MINIPAIRS_H_

#include "cabletopo.h"
#include "cabletoptable.h"
#include "cablewavtable.h"


NTSTATUS
CreateMiniportWaveRTSimpleAudioSample
(
    _Out_       PUNKNOWN *,
    _In_        REFCLSID,
    _In_opt_    PUNKNOWN,
    _In_        POOL_FLAGS,
    _In_        PUNKNOWN,
    _In_opt_    PVOID,
    _In_        PENDPOINT_MINIPAIR
);

NTSTATUS
CreateMiniportTopologySimpleAudioSample
(
    _Out_       PUNKNOWN *,
    _In_        REFCLSID,
    _In_opt_    PUNKNOWN,
    _In_        POOL_FLAGS,
    _In_        PUNKNOWN,
    _In_opt_    PVOID,
    _In_        PENDPOINT_MINIPAIR
);

/*********************************************************************
* Render half of a cable ("LiveVoice A Input" / "LiveVoice B Input").*
* LiveVoice plays into bus A; an app plays into bus B.               *
*                                                                    *
*              +------+                +------+                      *
*              | Wave |                | Topo |                      *
*              |      |                |      |                      *
* Player   --->|0    1|--------------->|0    1|---> "LiveVoice A Input"*
*              |      |                |      |                      *
*              +------+                +------+                      *
*********************************************************************/
static
PHYSICALCONNECTIONTABLE CableRenderTopologyPhysicalConnections[] =
{
    {
        KSPIN_TOPO_WAVEOUT_SOURCE,  // TopologyIn
        KSPIN_WAVE_RENDER3_SOURCE,  // WaveOut
        CONNECTIONTYPE_WAVE_OUTPUT
    }
};

/*********************************************************************
* Capture half of a cable ("LiveVoice A" / "LiveVoice B").            *
* An app records "LiveVoice A" as its microphone; LiveVoice records   *
* "LiveVoice B" to translate what the app played.                    *
*                                                                    *
*                     +------+    +------+                           *
*                     | Topo |    | Wave |                           *
*                     |      |    |      |                           *
* "LiveVoice A"  ---> |0    1|===>|0    1|---> Recorder             *
*                     |      |    |      |                           *
*                     +------+    +------+                           *
*********************************************************************/
static
PHYSICALCONNECTIONTABLE CableCaptureTopologyPhysicalConnections[] =
{
    {
        KSPIN_TOPO_BRIDGE,          // TopologyOut
        KSPIN_WAVE_BRIDGE,          // WaveIn
        CONNECTIONTYPE_TOPOLOGY_OUTPUT
    }
};

#define LIVEVOICE_RENDER_MINIPAIR(N)                                             \
static                                                                          \
ENDPOINT_MINIPAIR CableRender##N##Miniports =                                   \
{                                                                               \
    eCableRender##N,                                                            \
    L"TopologyRender" #N,                                                      \
    NULL,                                                                       \
    CreateMiniportTopologySimpleAudioSample,                                    \
    &CableRender##N##TopoFilterDescriptor,                                      \
    0, NULL,                                                                    \
    L"WaveRender" #N,                                                          \
    NULL,                                                                       \
    CreateMiniportWaveRTSimpleAudioSample,                                      \
    &CableRenderWaveFilterDescriptor,                                           \
    0,                                                                          \
    NULL,                                                                       \
    CABLE_CHANNELS,                                                             \
    CableRenderPinDeviceFormatsAndModes,                                        \
    SIZEOF_ARRAY(CableRenderPinDeviceFormatsAndModes),                          \
    CableRenderTopologyPhysicalConnections,                                     \
    SIZEOF_ARRAY(CableRenderTopologyPhysicalConnections),                       \
    ENDPOINT_NO_FLAGS,                                                          \
};

#define LIVEVOICE_CAPTURE_MINIPAIR(N)                                            \
static                                                                          \
ENDPOINT_MINIPAIR CableCapture##N##Miniports =                                  \
{                                                                               \
    eCableCapture##N,                                                           \
    L"TopologyCapture" #N,                                                     \
    NULL,                                                                       \
    CreateMiniportTopologySimpleAudioSample,                                    \
    &CableCapture##N##TopoFilterDescriptor,                                     \
    0, NULL,                                                                    \
    L"WaveCapture" #N,                                                         \
    NULL,                                                                       \
    CreateMiniportWaveRTSimpleAudioSample,                                      \
    &CableCaptureWaveFilterDescriptor,                                          \
    0,                                                                          \
    NULL,                                                                       \
    CABLE_CHANNELS,                                                             \
    CableCapturePinDeviceFormatsAndModes,                                       \
    SIZEOF_ARRAY(CableCapturePinDeviceFormatsAndModes),                         \
    CableCaptureTopologyPhysicalConnections,                                    \
    SIZEOF_ARRAY(CableCaptureTopologyPhysicalConnections),                      \
    ENDPOINT_NO_FLAGS,                                                          \
};

LIVEVOICE_RENDER_MINIPAIR(1)
LIVEVOICE_RENDER_MINIPAIR(2)

LIVEVOICE_CAPTURE_MINIPAIR(1)
LIVEVOICE_CAPTURE_MINIPAIR(2)

//=============================================================================
//
// Render miniport pairs, in cable order.
//
static
PENDPOINT_MINIPAIR  g_RenderEndpoints[] =
{
    &CableRender1Miniports,
    &CableRender2Miniports,
};

#define g_cRenderEndpoints  (SIZEOF_ARRAY(g_RenderEndpoints))

//=============================================================================
//
// Capture miniport pairs, in cable order.
//
static
PENDPOINT_MINIPAIR  g_CaptureEndpoints[] =
{
    &CableCapture1Miniports,
    &CableCapture2Miniports,
};

#define g_cCaptureEndpoints (SIZEOF_ARRAY(g_CaptureEndpoints))

C_ASSERT(g_cRenderEndpoints == LIVEVOICE_CABLE_COUNT);
C_ASSERT(g_cCaptureEndpoints == LIVEVOICE_CABLE_COUNT);

//=============================================================================
//
// Total miniports = # endpoints * 2 (topology + wave).
//
#define g_MaxMiniports  ((g_cRenderEndpoints + g_cCaptureEndpoints) * 2)

#endif // _SIMPLEAUDIOSAMPLE_MINIPAIRS_H_
