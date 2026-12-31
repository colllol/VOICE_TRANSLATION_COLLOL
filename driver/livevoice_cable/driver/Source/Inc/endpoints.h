/*++

Copyright (c) Microsoft Corporation All Rights Reserved

Module Name:

    endpoints.h

Abstract:

    Node and Pin numbers and other common definitions for simple audio sample.
--*/

#ifndef _SIMPLEAUDIOSAMPLE_ENDPOINTS_H_
#define _SIMPLEAUDIOSAMPLE_ENDPOINTS_H_

// LiveVoice device name {5C71D39A-86E2-4F08-A41B-2D9E6407C38F}
#define STATIC_NAME_SIMPLE_AUDIO_SAMPLE\
    0x5c71d39a, 0x86e2, 0x4f08, 0xa4, 0x1b, 0x2d, 0x9e, 0x64, 0x07, 0xc3, 0x8f
DEFINE_GUIDSTRUCT("5C71D39A-86E2-4F08-A41B-2D9E6407C38F", NAME_SIMPLE_AUDIO_SAMPLE);
#define NAME_SIMPLE_AUDIO_SAMPLE DEFINE_GUIDNAMED(NAME_SIMPLE_AUDIO_SAMPLE)

//
// Endpoint names. Windows names an endpoint after the name of its topology
// filter's connector pin; these GUIDs are those pin names, and the INF
// writes the text for each under MediaCategories\{guid}\Name in the
// device's software key. Cable 1 (bus A): "LiveVoice A Input" for the
// render endpoint, "LiveVoice A" for the capture endpoint. Cable 2
// (bus B): "LiveVoice B Input" / "LiveVoice B". KEEP IN SYNC with
// LiveVoice.inx.
//

// {B39E1D64-0A75-4682-C5F9-7142E8D036B1}
#define STATIC_NAME_LIVEVOICE_RENDER1 \
    0xb39e1d64, 0x0a75, 0x4682, 0xc5, 0xf9, 0x71, 0x42, 0xe8, 0xd0, 0x36, 0xb1
DEFINE_GUIDSTRUCT("B39E1D64-0A75-4682-C5F9-7142E8D036B1", NAME_LIVEVOICE_RENDER1);
#define NAME_LIVEVOICE_RENDER1 DEFINE_GUIDNAMED(NAME_LIVEVOICE_RENDER1)

// {E85A6F13-2C49-4D97-B0E6-93F5271A6D08}
#define STATIC_NAME_LIVEVOICE_RENDER2 \
    0xe85a6f13, 0x2c49, 0x4d97, 0xb0, 0xe6, 0x93, 0xf5, 0x27, 0x1a, 0x6d, 0x08
DEFINE_GUIDSTRUCT("E85A6F13-2C49-4D97-B0E6-93F5271A6D08", NAME_LIVEVOICE_RENDER2);
#define NAME_LIVEVOICE_RENDER2 DEFINE_GUIDNAMED(NAME_LIVEVOICE_RENDER2)

// {7D0C52A8-94F6-4B31-9E02-61A8D73E5C40}
#define STATIC_NAME_LIVEVOICE_CAPTURE1 \
    0x7d0c52a8, 0x94f6, 0x4b31, 0x9e, 0x02, 0x61, 0xa8, 0xd7, 0x3e, 0x5c, 0x40
DEFINE_GUIDSTRUCT("7D0C52A8-94F6-4B31-9E02-61A8D73E5C40", NAME_LIVEVOICE_CAPTURE1);
#define NAME_LIVEVOICE_CAPTURE1 DEFINE_GUIDNAMED(NAME_LIVEVOICE_CAPTURE1)

// {19B84E57-678C-43F1-D2A5-40E9C6F8B172}
#define STATIC_NAME_LIVEVOICE_CAPTURE2 \
    0x19b84e57, 0x678c, 0x43f1, 0xd2, 0xa5, 0x40, 0xe9, 0xc6, 0xf8, 0xb1, 0x72
DEFINE_GUIDSTRUCT("19B84E57-678C-43F1-D2A5-40E9C6F8B172", NAME_LIVEVOICE_CAPTURE2);
#define NAME_LIVEVOICE_CAPTURE2 DEFINE_GUIDNAMED(NAME_LIVEVOICE_CAPTURE2)


//----------------------------------------------------
// New defines for the render endpoints.
//----------------------------------------------------

// Default pin instances.
#define MAX_INPUT_SYSTEM_STREAMS        1

// Wave pins - no mix, no offload
enum 
{
    KSPIN_WAVE_RENDER3_SINK_SYSTEM = 0, 
    KSPIN_WAVE_RENDER3_SOURCE
};

// Wave pins - offloading is NOT supported.
enum 
{
    KSPIN_WAVE_RENDER2_SINK_SYSTEM = 0, 
    KSPIN_WAVE_RENDER2_SINK_LOOPBACK, 
    KSPIN_WAVE_RENDER2_SOURCE
};

// Wave Topology nodes - offloading is NOT supported.
enum 
{
    KSNODE_WAVE_SUM = 0,
    KSNODE_WAVE_VOLUME,
    KSNODE_WAVE_MUTE,
    KSNODE_WAVE_PEAKMETER
};

// Topology pins.
enum
{
    KSPIN_TOPO_WAVEOUT_SOURCE = 0,
    KSPIN_TOPO_LINEOUT_DEST,
};

// Topology nodes.
enum
{
    KSNODE_TOPO_WAVEOUT_VOLUME = 0,
    KSNODE_TOPO_WAVEOUT_MUTE,
    KSNODE_TOPO_WAVEOUT_PEAKMETER
};

//----------------------------------------------------
// New defines for the capture endpoints.
//----------------------------------------------------

// Default pin instances.
#define MAX_INPUT_STREAMS           1       // Number of capture streams.

// Wave pins
enum 
{
    KSPIN_WAVE_BRIDGE = 0,
    KSPIN_WAVEIN_HOST,
};

// Wave Topology nodes.
enum 
{
    KSNODE_WAVE_ADC = 0
};

// Wave Topology nodes.
enum 
{
    KSNODE_WAVE_DAC = 0
};

// topology pins.
enum
{
    KSPIN_TOPO_MIC_ELEMENTS,
    KSPIN_TOPO_BRIDGE
};

// topology nodes.
enum
{
    KSNODE_TOPO_VOLUME,
    KSNODE_TOPO_MUTE,
    KSNODE_TOPO_PEAKMETER
};

// data format attribute range definitions.
static
KSATTRIBUTE PinDataRangeSignalProcessingModeAttribute =
{
    sizeof(KSATTRIBUTE),
    0,
    STATICGUIDOF(KSATTRIBUTEID_AUDIOSIGNALPROCESSING_MODE),
};

static
PKSATTRIBUTE PinDataRangeAttributes[] =
{
    &PinDataRangeSignalProcessingModeAttribute,
};

static
KSATTRIBUTE_LIST PinDataRangeAttributeList =
{
    ARRAYSIZE(PinDataRangeAttributes),
    PinDataRangeAttributes,
};

#endif // _SIMPLEAUDIOSAMPLE_ENDPOINTS_H_
