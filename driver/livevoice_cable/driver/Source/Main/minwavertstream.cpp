#include "definitions.h"
#include <limits.h>
#include <ks.h>
#include "endpoints.h"
#include "minwavert.h"
#include "minwavertstream.h"
#define MINWAVERTSTREAM_POOLTAG 'SRWM'

#pragma warning (disable : 4127)

//=============================================================================
// CMiniportWaveRTStream
//=============================================================================

//=============================================================================
// LiveVoice: the largest audio buffer a stream accepts (see AllocateAudioBuffer).
#define LIVEVOICE_MAX_BUFFER_BYTES   (2 * 1024 * 1024)

#pragma code_seg("PAGE")
CMiniportWaveRTStream::~CMiniportWaveRTStream
( 
    void 
)
/*++

Routine Description:

  Destructor for wavertstream 

Arguments:

Return Value:

  NT status code.

--*/
{
    PAGED_CODE();

    // LiveVoice: the timer first. Its callback (TimerNotifyRT) uses the
    // miniport, the format and the notification list, which are released
    // below; the sample deleted the timer only after freeing them.
    if (m_pNotificationTimer)
    {
        ExDeleteTimer
        (
            m_pNotificationTimer, 
            TRUE, // Cancel the timer if it is currently set.
            TRUE, // Wait for the timer to finish expiring and for any callback to a ExTimerCallback routine to finish.
            NULL
         );
        m_pNotificationTimer = NULL;
    }

    // Since we just cancelled the notification timer, wait for all queued 
    // DPCs to complete before we free the notification DPC.
    //
    KeFlushQueuedDpcs();

    // LiveVoice: and the notification events the client did not unregister
    // (the sample leaked their entries). Flink is NULL only if Init never
    // got as far as setting the list up.
    while (m_NotificationList.Flink != NULL && !IsListEmpty(&m_NotificationList))
    {
        PLIST_ENTRY le = RemoveHeadList(&m_NotificationList);
        ExFreePoolWithTag(CONTAINING_RECORD(le, NotificationListEntry, ListEntry), MINWAVERTSTREAM_POOLTAG);
    }

    if (NULL != m_pMiniport)
    {
    
        if (m_bUnregisterStream)
        {
            m_pMiniport->StreamClosed(m_ulPin, this);
            m_bUnregisterStream = FALSE;
        }
        
        m_pMiniport->Release();
        m_pMiniport = NULL;
    }

    if (m_pDpc)
    {
        ExFreePoolWithTag( m_pDpc, MINWAVERTSTREAM_POOLTAG );
        m_pDpc = NULL;
    }

    if (m_pTimer)
    {
        ExFreePoolWithTag( m_pTimer, MINWAVERTSTREAM_POOLTAG );
        m_pTimer = NULL;
    }

    if (m_pbMuted)
    {
        ExFreePoolWithTag( m_pbMuted, MINWAVERTSTREAM_POOLTAG );
        m_pbMuted = NULL;
    }

    if (m_plVolumeLevel)
    {
        ExFreePoolWithTag( m_plVolumeLevel, MINWAVERTSTREAM_POOLTAG );
        m_plVolumeLevel = NULL;
    }

    if (m_plPeakMeter)
    {
        ExFreePoolWithTag( m_plPeakMeter, MINWAVERTSTREAM_POOLTAG );
        m_plPeakMeter = NULL;
    }

    if (m_pWfExt)
    {
        ExFreePoolWithTag( m_pWfExt, MINWAVERTSTREAM_POOLTAG );
        m_pWfExt = NULL;
    }

    DPF_ENTER(("[CMiniportWaveRTStream::~CMiniportWaveRTStream]"));
} // ~CMiniportWaveRTStream

//=============================================================================
#pragma code_seg("PAGE")

NTSTATUS
CMiniportWaveRTStream::Init
( 
    _In_ PCMiniportWaveRT           Miniport_,
    _In_ PPORTWAVERTSTREAM          PortStream_,
    _In_ ULONG                      Pin_,
    _In_ BOOLEAN                    Capture_,
    _In_ PKSDATAFORMAT              DataFormat_,
    _In_ GUID                       SignalProcessingMode
)
/*++

Routine Description:

  Initializes the stream object.

Arguments:

  Miniport_ -

  Pin_ -

  DataFormat -

  SignalProcessingMode - The driver uses the signalProcessingMode to configure
    driver and/or hardware specific signal processing to be applied to this new
    stream.

Return Value:

  NT status code.

--*/
{
    PAGED_CODE();

    PWAVEFORMATEX pWfEx = NULL;
    NTSTATUS ntStatus = STATUS_SUCCESS;

    m_pMiniport = NULL;
    m_ulPin = 0;
    m_bUnregisterStream = FALSE;
    m_bCapture = FALSE;
    m_ulDmaBufferSize = 0;
    m_pDmaBuffer = NULL;
    m_ulNotificationsPerBuffer = 0;
    m_KsState = KSSTATE_STOP;
    m_pTimer = NULL;
    m_pDpc = NULL;
    m_llPacketCounter = 0;
    m_ullPlayPosition = 0;
    m_ullWritePosition = 0;
    m_ullDmaTimeStamp = 0;
    m_hnsElapsedTimeCarryForward = 0;
    m_ulDmaMovementRate = 0;
    m_byteDisplacementCarryForward = 0;
    m_bLfxEnabled = FALSE;
    m_pbMuted = NULL;
    m_plVolumeLevel = NULL;
    m_plPeakMeter = NULL;
    m_pWfExt = NULL;
    m_ullLinearPosition = 0;
    m_ullPresentationPosition = 0;
    m_ulContentId = 0;
    m_ulCurrentWritePosition = 0;
    m_ulLastOsReadPacket = ULONG_MAX;
    m_ulLastOsWritePacket = ULONG_MAX;
    m_IsCurrentWritePositionUpdated = 0;
    m_SignalProcessingMode = SignalProcessingMode;
    m_bEoSReceived = FALSE;
    m_bLastBufferRendered = FALSE;

    m_ulCable = 0;
    m_ulCableFormat = CABLE_FMT_PCM16;
    m_bCopyProtected = FALSE;

    m_pPortStream = PortStream_;
    InitializeListHead(&m_NotificationList);

    // Initialize the spinlock to synchronize position updates
    KeInitializeSpinLock(&m_PositionSpinLock);

    m_pNotificationTimer = ExAllocateTimer(
         TimerNotifyRT,
         this,
         EX_TIMER_HIGH_RESOLUTION
    );
    if (!m_pNotificationTimer)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    pWfEx = GetWaveFormatEx(DataFormat_);
    if (NULL == pWfEx) 
    { 
        return STATUS_UNSUCCESSFUL; 
    }

    m_pMiniport = reinterpret_cast<CMiniportWaveRT*>(Miniport_);
    if (m_pMiniport == NULL)
    {
        return STATUS_INVALID_PARAMETER;
    }
    m_pMiniport->AddRef();
    if (!NT_SUCCESS(ntStatus))
    {
        return ntStatus;
    }
    m_ulPin = Pin_;
    m_bCapture = Capture_;
    m_ulDmaMovementRate = pWfEx->nAvgBytesPerSec;

    m_pDpc = (PRKDPC)ExAllocatePool2(POOL_FLAG_NON_PAGED, sizeof(KDPC), MINWAVERTSTREAM_POOLTAG);
    if (!m_pDpc)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    // LiveVoice: keep the WAVEFORMATEX, or the WAVEFORMATEXTENSIBLE, that IsFormatSupported has
    // checked, and nothing after it. The sample copied as much as cbSize said, which PCM formats
    // don't even have to set, and which can reach past the end of the client's format.
    ULONG cbFormat = sizeof(WAVEFORMATEX);
    if (pWfEx->wFormatTag == WAVE_FORMAT_EXTENSIBLE)
    {
        cbFormat = sizeof(WAVEFORMATEXTENSIBLE);
    }
    m_pWfExt = (PWAVEFORMATEXTENSIBLE)ExAllocatePool2(POOL_FLAG_NON_PAGED, sizeof(WAVEFORMATEXTENSIBLE), MINWAVERTSTREAM_POOLTAG);
    if (m_pWfExt == NULL)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }
    RtlCopyMemory(m_pWfExt, pWfEx, cbFormat);
    m_pWfExt->Format.cbSize = (WORD)(cbFormat - sizeof(WAVEFORMATEX));

    m_pbMuted = (PBOOL)ExAllocatePool2(POOL_FLAG_NON_PAGED, m_pWfExt->Format.nChannels * sizeof(BOOL), MINWAVERTSTREAM_POOLTAG);
    if (m_pbMuted == NULL)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    m_plVolumeLevel = (PLONG)ExAllocatePool2(POOL_FLAG_NON_PAGED, m_pWfExt->Format.nChannels * sizeof(LONG), MINWAVERTSTREAM_POOLTAG);
    if (m_plVolumeLevel == NULL)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    m_plPeakMeter = (PLONG)ExAllocatePool2(POOL_FLAG_NON_PAGED, m_pWfExt->Format.nChannels * sizeof(LONG), MINWAVERTSTREAM_POOLTAG);
    if (m_plPeakMeter == NULL)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    //
    // LiveVoice: the cable this stream is a half of, and how its samples
    // look. IsFormatSupported has already narrowed the format to one of
    // CablePinSupportedDeviceFormats.
    //
    m_ulCable = LIVEVOICE_CABLE_INDEX(m_pMiniport->GetDeviceType());
    if (m_pWfExt->Format.wFormatTag == WAVE_FORMAT_IEEE_FLOAT ||
        (m_pWfExt->Format.wFormatTag == WAVE_FORMAT_EXTENSIBLE &&
         m_pWfExt->Format.cbSize >= sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX) &&
         IsEqualGUIDAligned(m_pWfExt->SubFormat, KSDATAFORMAT_SUBTYPE_IEEE_FLOAT)))
    {
        m_ulCableFormat = CABLE_FMT_FLOAT32;
    }
    else if (m_pWfExt->Format.wBitsPerSample == 24)
    {
        m_ulCableFormat = CABLE_FMT_PCM24;
    }
    else
    {
        m_ulCableFormat = CABLE_FMT_PCM16;
    }
    if (m_pWfExt->Format.nChannels != CABLE_RING_CHANNELS ||
        m_pWfExt->Format.nBlockAlign != CableFormatFrameBytes(m_ulCableFormat) ||
        m_ulDmaMovementRate == 0 ||
        m_ulDmaMovementRate != m_pWfExt->Format.nSamplesPerSec * m_pWfExt->Format.nBlockAlign)
    {
        return STATUS_INVALID_PARAMETER;
    }

    //
    // Register this stream.
    //
    ntStatus = m_pMiniport->StreamCreated(m_ulPin, this);
    if (NT_SUCCESS(ntStatus))
    {
        m_bUnregisterStream = TRUE;
    }

    return ntStatus;
} // Init

//=============================================================================
#pragma code_seg("PAGE")
STDMETHODIMP_(NTSTATUS)
CMiniportWaveRTStream::NonDelegatingQueryInterface
( 
    _In_ REFIID  Interface,
    _COM_Outptr_ PVOID * Object 
)
/*++

Routine Description:

  QueryInterface

Arguments:

  Interface - GUID

  Object - interface pointer to be returned

Return Value:

  NT status code.

--*/
{
    PAGED_CODE();

    ASSERT(Object);

    if (IsEqualGUIDAligned(Interface, IID_IUnknown))
    {
        *Object = PVOID(PUNKNOWN(PMINIPORTWAVERTSTREAM(this)));
    }
    else if (IsEqualGUIDAligned(Interface, IID_IMiniportWaveRTStream))
    {
        *Object = PVOID(PMINIPORTWAVERTSTREAM(this));
    }
    else if (IsEqualGUIDAligned(Interface, IID_IMiniportWaveRTStreamNotification))
    {
        *Object = PVOID(PMINIPORTWAVERTSTREAMNOTIFICATION(this));
    }
    else if (IsEqualGUIDAligned(Interface, IID_IMiniportWaveRTInputStream) && (this->m_bCapture))
    {
        // This interface is supported only on capture streams
        *Object = PVOID(PMINIPORTWAVERTINPUTSTREAM(this));
    }
    else if (IsEqualGUIDAligned(Interface, IID_IMiniportWaveRTOutputStream))
    {
        // This interface is supported only on host render streams
        *Object = PVOID(PMINIPORTWAVERTOUTPUTSTREAM(this));
    }
    else if (IsEqualGUIDAligned(Interface, IID_IDrmAudioStream))
    {
        *Object = (PVOID)(IDrmAudioStream*)this;
    }
    else
    {
        *Object = NULL;
    }

    if (*Object)
    {
        PUNKNOWN(*Object)->AddRef();
        return STATUS_SUCCESS;
    }

    return STATUS_INVALID_PARAMETER;
} // NonDelegatingQueryInterface

//=============================================================================
#pragma code_seg("PAGE")
NTSTATUS CMiniportWaveRTStream::AllocateBufferWithNotification
(
    _In_    ULONG               NotificationCount_,
    _In_    ULONG               RequestedSize_,
    _Out_   PMDL                *AudioBufferMdl_,
    _Out_   ULONG               *ActualSize_,
    _Out_   ULONG               *OffsetFromFirstPage_,
    _Out_   MEMORY_CACHING_TYPE *CacheType_
)
{
    PAGED_CODE();

    if ( (0 == RequestedSize_) || (RequestedSize_ < m_pWfExt->Format.nBlockAlign) )
    { 
        return STATUS_UNSUCCESSFUL; 
    }
    
    // LiveVoice: one buffer per stream (a second allocation would lose the
    // first's pages and mapping), and not an unbounded one: a client could
    // pin up to 4 GiB of non-paged memory with one request, and a stalled
    // timer works through the whole buffer in one tick at DISPATCH_LEVEL.
    // 2 MiB is 5 s of 48 kHz stereo float; Windows asks for tens of
    // milliseconds.
    if (m_pDmaBuffer != NULL)
    {
        return STATUS_INVALID_DEVICE_STATE;
    }
    if (RequestedSize_ > LIVEVOICE_MAX_BUFFER_BYTES)
    {
        return STATUS_INVALID_PARAMETER;
    }

    // LiveVoice: every packet a whole number of frames, and the packets
    // exactly filling the buffer. The sample checked the second before
    // rounding the size down to whole frames, which could undo it: then
    // packets ran across the buffer's end, and GetReadPacket and
    // SetWritePacket pointed the client at the wrong bytes after one lap.
    if ((NotificationCount_ == 0) ||
        (RequestedSize_ % ((ULONGLONG)NotificationCount_ * m_pWfExt->Format.nBlockAlign) != 0))
    {
        return STATUS_INVALID_PARAMETER;
    }

    // LiveVoice: the stream moves on a 1 ms timer (TimerNotifyRT), so it
    // can't complete packets shorter than that.
    if ((ULONGLONG)(RequestedSize_ / NotificationCount_) * 1000 < m_ulDmaMovementRate)
    {
        return STATUS_UNSUCCESSFUL;
    }

    PHYSICAL_ADDRESS highAddress;
    highAddress.HighPart = 0;
    highAddress.LowPart = MAXULONG;

    PMDL pBufferMdl = m_pPortStream->AllocatePagesForMdl (highAddress, RequestedSize_);

    if (NULL == pBufferMdl)
    {
        return STATUS_UNSUCCESSFUL;
    }

    // LiveVoice: AllocatePagesForMdl may give fewer bytes than asked for, and
    // the cable reads and writes the whole size it was told.
    if (MmGetMdlByteCount(pBufferMdl) < RequestedSize_)
    {
        m_pPortStream->FreePagesFromMdl(pBufferMdl);
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    // From MSDN: 
    // "Since the Windows audio stack does not support a mechanism to express memory access 
    //  alignment requirements for buffers, audio drivers must select a caching type for mapped
    //  memory buffers that does not impose platform-specific alignment requirements. In other 
    //  words, the caching type used by the audio driver for mapped memory buffers, must not make 
    //  assumptions about the memory alignment requirements for any specific platform.
    //
    //  This method maps the physical memory pages in the MDL into kernel-mode virtual memory. 
    //  Typically, the miniport driver calls this method if it requires software access to the 
    //  scatter-gather list for an audio buffer. In this case, the storage for the scatter-gather 
    //  list must have been allocated by the IPortWaveRTStream::AllocatePagesForMdl or 
    //  IPortWaveRTStream::AllocateContiguousPagesForMdl method. 
    //
    //  A WaveRT miniport driver should not require software access to the audio buffer itself."
    //   
    m_pDmaBuffer = (BYTE*)m_pPortStream->MapAllocatedPages(pBufferMdl, MmCached);
    // LiveVoice: without the mapping the cable can't reach the audio. The
    // sample reported success anyway, and the stream ran in silence.
    if (m_pDmaBuffer == NULL)
    {
        m_pPortStream->FreePagesFromMdl(pBufferMdl);
        return STATUS_INSUFFICIENT_RESOURCES;
    }
    m_ulNotificationsPerBuffer = NotificationCount_;
    m_ulDmaBufferSize = RequestedSize_;

    *AudioBufferMdl_ = pBufferMdl;
    *ActualSize_ = RequestedSize_;
    *OffsetFromFirstPage_ = 0;
    *CacheType_ = MmCached;

    return STATUS_SUCCESS;
}

//=============================================================================
#pragma code_seg("PAGE")
VOID CMiniportWaveRTStream::FreeBufferWithNotification
(
    _In_        PMDL    Mdl_,
    _In_        ULONG   Size_
)
{
    UNREFERENCED_PARAMETER(Size_);

    PAGED_CODE();

    // LiveVoice: take the buffer away from the timer first, under its lock,
    // and only then unmap it: the sample unmapped it while a tick could be
    // copying audio into it (UpdatePosition returns at once without a size).
    BYTE* pMapped;
    KIRQL oldIrql;
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);
    pMapped = m_pDmaBuffer;
    m_pDmaBuffer = NULL;
    m_ulDmaBufferSize = 0;
    m_ulNotificationsPerBuffer = 0;
    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    if (Mdl_ != NULL)
    {
        if (pMapped != NULL)
        {
            m_pPortStream->UnmapAllocatedPages(pMapped, Mdl_);
        }

        m_pPortStream->FreePagesFromMdl(Mdl_);
    }

    return;
}

//=============================================================================
// LiveVoice: not paged, and the list only under m_PositionSpinLock: the 1 ms
// timer (TimerNotifyRT) walks it at DISPATCH_LEVEL while the stream runs,
// and the sample changed it without the lock, so an unregister could free
// an entry the timer was about to set.
#pragma code_seg()
NTSTATUS CMiniportWaveRTStream::RegisterNotificationEvent
(
    _In_ PKEVENT NotificationEvent_
)
{
    KIRQL oldIrql;

    NotificationListEntry *nleNew = (NotificationListEntry*)ExAllocatePool2( 
        POOL_FLAG_NON_PAGED,
        sizeof(NotificationListEntry),
        MINWAVERTSTREAM_POOLTAG);
    if (NULL == nleNew)
    {
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    nleNew->NotificationEvent = NotificationEvent_;

    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);

    // Fail if the notification event already exists in our list.
    if (!IsListEmpty(&m_NotificationList))
    {
        PLIST_ENTRY leCurrent = m_NotificationList.Flink;
        while (leCurrent != &m_NotificationList)
        {
            NotificationListEntry* nleCurrent = CONTAINING_RECORD( leCurrent, NotificationListEntry, ListEntry);
            if (nleCurrent->NotificationEvent == NotificationEvent_)
            {
                KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);
                ExFreePoolWithTag( nleNew, MINWAVERTSTREAM_POOLTAG );
                return STATUS_UNSUCCESSFUL;
            }

            leCurrent = leCurrent->Flink;
        }
    }

    InsertTailList(&m_NotificationList, &(nleNew->ListEntry));

    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);
    
    return STATUS_SUCCESS;
}

//=============================================================================
#pragma code_seg()
NTSTATUS CMiniportWaveRTStream::UnregisterNotificationEvent
(
    _In_ PKEVENT NotificationEvent_
)
{
    KIRQL oldIrql;
    NotificationListEntry* nleFound = NULL;

    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);

    if (!IsListEmpty(&m_NotificationList))
    {
        PLIST_ENTRY leCurrent = m_NotificationList.Flink;
        while (leCurrent != &m_NotificationList)
        {
            NotificationListEntry* nleCurrent = CONTAINING_RECORD( leCurrent, NotificationListEntry, ListEntry);
            if (nleCurrent->NotificationEvent == NotificationEvent_)
            {
                RemoveEntryList( leCurrent );
                nleFound = nleCurrent;
                break;
            }

            leCurrent = leCurrent->Flink;
        }
    }

    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    if (nleFound == NULL)
    {
        return STATUS_NOT_FOUND;
    }
    ExFreePoolWithTag( nleFound, MINWAVERTSTREAM_POOLTAG );
    return STATUS_SUCCESS;
}


//=============================================================================
#pragma code_seg("PAGE")
NTSTATUS CMiniportWaveRTStream::GetClockRegister
(
    _Out_ PKSRTAUDIO_HWREGISTER Register_
)
{
    UNREFERENCED_PARAMETER(Register_);

    PAGED_CODE();

    return STATUS_NOT_IMPLEMENTED;
}

//=============================================================================
#pragma code_seg("PAGE")
NTSTATUS CMiniportWaveRTStream::GetPositionRegister
(
    _Out_ PKSRTAUDIO_HWREGISTER Register_
)
{
    UNREFERENCED_PARAMETER(Register_);

    PAGED_CODE();

    return STATUS_NOT_IMPLEMENTED;
}

//=============================================================================
#pragma code_seg("PAGE")
VOID CMiniportWaveRTStream::GetHWLatency
(
    _Out_ PKSRTAUDIO_HWLATENCY  Latency_
)
{
    PAGED_CODE();

    ASSERT(Latency_);

    Latency_->ChipsetDelay = 0;
    Latency_->CodecDelay = 0;
    Latency_->FifoSize = 0;
}

//=============================================================================
#pragma code_seg("PAGE")
VOID CMiniportWaveRTStream::FreeAudioBuffer
(
_In_opt_    PMDL        Mdl_,
_In_        ULONG       Size_
)
{
    UNREFERENCED_PARAMETER(Size_);

    PAGED_CODE();

    // LiveVoice: take the buffer away from the timer first, under its lock,
    // and only then unmap it: the sample unmapped it while a tick could be
    // copying audio into it (UpdatePosition returns at once without a size).
    BYTE* pMapped;
    KIRQL oldIrql;
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);
    pMapped = m_pDmaBuffer;
    m_pDmaBuffer = NULL;
    m_ulDmaBufferSize = 0;
    m_ulNotificationsPerBuffer = 0;
    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    if (Mdl_ != NULL)
    {
        if (pMapped != NULL)
        {
            m_pPortStream->UnmapAllocatedPages(pMapped, Mdl_);
        }

        m_pPortStream->FreePagesFromMdl(Mdl_);
    }
}

//=============================================================================
#pragma code_seg("PAGE")
NTSTATUS CMiniportWaveRTStream::AllocateAudioBuffer
(
_In_    ULONG                   RequestedSize_,
_Out_   PMDL                   *AudioBufferMdl_,
_Out_   ULONG                  *ActualSize_,
_Out_   ULONG                  *OffsetFromFirstPage_,
_Out_   MEMORY_CACHING_TYPE    *CacheType_
)
{
    PAGED_CODE();

    if ((0 == RequestedSize_) || (RequestedSize_ < m_pWfExt->Format.nBlockAlign))
    {
        return STATUS_UNSUCCESSFUL;
    }

    // LiveVoice: one buffer per stream (a second allocation would lose the
    // first's pages and mapping), and not an unbounded one: a client could
    // pin up to 4 GiB of non-paged memory with one request, and a stalled
    // timer works through the whole buffer in one tick at DISPATCH_LEVEL.
    // 2 MiB is 5 s of 48 kHz stereo float; Windows asks for tens of
    // milliseconds.
    if (m_pDmaBuffer != NULL)
    {
        return STATUS_INVALID_DEVICE_STATE;
    }
    if (RequestedSize_ > LIVEVOICE_MAX_BUFFER_BYTES)
    {
        return STATUS_INVALID_PARAMETER;
    }

    RequestedSize_ -= RequestedSize_ % (m_pWfExt->Format.nBlockAlign);

    PHYSICAL_ADDRESS highAddress;
    highAddress.HighPart = 0;
    highAddress.LowPart = MAXULONG;

    PMDL pBufferMdl = m_pPortStream->AllocatePagesForMdl(highAddress, RequestedSize_);

    if (NULL == pBufferMdl)
    {
        return STATUS_UNSUCCESSFUL;
    }

    // LiveVoice: AllocatePagesForMdl may give fewer bytes than asked for, and
    // the cable reads and writes the whole size it was told.
    if (MmGetMdlByteCount(pBufferMdl) < RequestedSize_)
    {
        m_pPortStream->FreePagesFromMdl(pBufferMdl);
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    // From MSDN: 
    // "Since the Windows audio stack does not support a mechanism to express memory access 
    //  alignment requirements for buffers, audio drivers must select a caching type for mapped
    //  memory buffers that does not impose platform-specific alignment requirements. In other 
    //  words, the caching type used by the audio driver for mapped memory buffers, must not make 
    //  assumptions about the memory alignment requirements for any specific platform.
    //
    //  This method maps the physical memory pages in the MDL into kernel-mode virtual memory. 
    //  Typically, the miniport driver calls this method if it requires software access to the 
    //  scatter-gather list for an audio buffer. In this case, the storage for the scatter-gather 
    //  list must have been allocated by the IPortWaveRTStream::AllocatePagesForMdl or 
    //  IPortWaveRTStream::AllocateContiguousPagesForMdl method. 
    //
    //  A WaveRT miniport driver should not require software access to the audio buffer itself."
    //   
    m_pDmaBuffer = (BYTE*)m_pPortStream->MapAllocatedPages(pBufferMdl, MmCached);
    // LiveVoice: as in AllocateBufferWithNotification.
    if (m_pDmaBuffer == NULL)
    {
        m_pPortStream->FreePagesFromMdl(pBufferMdl);
        return STATUS_INSUFFICIENT_RESOURCES;
    }

    m_ulDmaBufferSize = RequestedSize_;
    m_ulNotificationsPerBuffer = 0;

    *AudioBufferMdl_ = pBufferMdl;
    *ActualSize_ = RequestedSize_;
    *OffsetFromFirstPage_ = 0;
    *CacheType_ = MmCached;

    return STATUS_SUCCESS;
}

//=============================================================================
#pragma code_seg()
NTSTATUS CMiniportWaveRTStream::GetPosition
(
    _Out_   KSAUDIO_POSITION    *Position_
)
{
    NTSTATUS ntStatus;

    KIRQL oldIrql;
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);

    if (m_KsState == KSSTATE_RUN)
    {
        //
        // Get the current time and update position.
        //
        LARGE_INTEGER ilQPC = KeQueryPerformanceCounter(NULL);
        UpdatePosition(ilQPC);
    }

    Position_->PlayOffset = m_ullPlayPosition;
    Position_->WriteOffset = m_ullWritePosition;

    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    ntStatus = STATUS_SUCCESS;
    
    return ntStatus;
}

//=============================================================================
// CMiniportWaveRTStream::GetReadPacket
//
//  Returns information about the next packet for the OS to read.
//
// Return value
//
//  Returns STATUS_DEVICE_NOT_READY if no new packets are available.
//
// IRQL - PASSIVE_LEVEL
//
// Remarks
//  Although called at passive level, this routine is non-paged code because
//  it is called in the streaming path where page faults should be avoided.
//
// ISSUE-2014/10/4 Will this work correctly across pause/play?
#pragma code_seg()
_IRQL_requires_max_(PASSIVE_LEVEL)
NTSTATUS CMiniportWaveRTStream::GetReadPacket
(
    _Out_ ULONG* PacketNumber,
    _Out_ DWORD* Flags,
    _Out_ ULONG64* PerformanceCounterValue,
    _Out_ BOOL* MoreData
)
{
    ULONG availablePacketNumber;
    ULONG droppedPackets;

    // The call must be from event driven mode
    if (m_ulNotificationsPerBuffer == 0)
    {
        return STATUS_NOT_SUPPORTED;
    }

    *Flags = 0;

    if (m_KsState < KSSTATE_PAUSE)
    {
        return STATUS_INVALID_DEVICE_STATE;
    }

    KIRQL oldIrql;
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);

    LONGLONG packetCounter = m_llPacketCounter;
    ULONGLONG ullLinearPosition = m_ullLinearPosition;
    ULONGLONG hnsElapsedTimeCarryForward = m_hnsElapsedTimeCarryForward;
    ULONGLONG ullDmaTimeStamp = m_ullDmaTimeStamp;
    // LiveVoice: read once, here: a Free call zeroes both (under this lock)
    // at any time, and the divisions below must not see a zero.
    ULONG ulNotifications = m_ulNotificationsPerBuffer;
    ULONG ulBufferSize = m_ulDmaBufferSize;

    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    if (ulNotifications == 0 || ulBufferSize == 0)
    {
        return STATUS_NOT_SUPPORTED;
    }

    // The 0-based number of the last completed packet
    // FUTURE-2014/10/27 Update to allow different numbers of packets per WaveRT buffer
    availablePacketNumber = LODWORD(packetCounter - 1);  // Note this might be ULONG_MAX if called during the first packet

    // If no new packets are available...
    if (packetCounter == 0 || availablePacketNumber == m_ulLastOsReadPacket)
    {
        return STATUS_DEVICE_NOT_READY;
    }

    // If more than one packet has transferred since the last packet read by
    // the OS, then those were dropped. That is, a glitch occurred.
    droppedPackets = availablePacketNumber - m_ulLastOsReadPacket - 1;
    if (droppedPackets > 0)
    {
        // Trace a glitch
    }

    // Return next packet number to be read
    *PacketNumber = availablePacketNumber;

    // Compute and return the timestamp of the start of the available packet: the OS wants the sampling
    // instant of its first sample. In a real hardware driver, the timestamp would be computed in a driver
    // and hardware specific manner. In this sample driver, it is extrapolated from the sample driver's
    // internal simulated position correlation [m_ullLinearPosition @ m_ullDmaTimeStamp] and the sample's
    // internal 64-bit packet counter, subtracting 1 from the packet counter to compute the time at the
    // start of that last completed packet.
    // LiveVoice: the sample computed the packet's end, one packet late, and turned 100 ns units into
    // performance counter ticks as hns * frequency, which overflows 64 bits after 51 hours of uptime at
    // the usual 10 MHz (CableHnsToQpc).
    ULONGLONG linearPositionOfAvailablePacket = (ULONGLONG)(packetCounter - 1) * (ulBufferSize / ulNotifications);
    // Need to divide by (1000 * 10000 because m_ulDmaMovementRate is average bytes per sec
    ULONGLONG carryForwardBytes = (hnsElapsedTimeCarryForward * m_ulDmaMovementRate) / 10000000;
    ULONGLONG deltaLinearPosition = ullLinearPosition + carryForwardBytes - linearPositionOfAvailablePacket;
    ULONGLONG deltaTimeInHns = deltaLinearPosition * 10000000 / m_ulDmaMovementRate;
    ULONGLONG timeOfAvailablePacketInHns = ullDmaTimeStamp - deltaTimeInHns;
    ULONGLONG timeOfAvailablePacketInQpc = CableHnsToQpc(timeOfAvailablePacketInHns, (ULONGLONG)m_ullPerformanceCounterFrequency.QuadPart);

    *PerformanceCounterValue = timeOfAvailablePacketInQpc;

    // No flags are defined yet
    *Flags = 0;

    // This sample does not internally buffer data so there is never more data
    // than revealed by the results from this routine.
    *MoreData = FALSE;

    // Update the last packet read by the OS
    m_ulLastOsReadPacket = availablePacketNumber;

    return STATUS_SUCCESS;
}

#pragma code_seg()
_IRQL_requires_max_(PASSIVE_LEVEL)
NTSTATUS CMiniportWaveRTStream::SetWritePacket
(
    _In_ ULONG      PacketNumber,
    _In_ DWORD      Flags,
    _In_ ULONG      EosPacketLength
)
{
    UNREFERENCED_PARAMETER(EosPacketLength);
    NTSTATUS ntStatus;

    // The call must be from event driven mode
    if (m_ulNotificationsPerBuffer == 0)
    {
        return STATUS_NOT_SUPPORTED;
    }

    ULONG oldLastOsWritePacket = m_ulLastOsWritePacket;

    // This function should not be called once EoS has been set.
    if (m_bEoSReceived)
    {
        return STATUS_INVALID_DEVICE_STATE;
    }

    KIRQL oldIrql;
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);
    // 1-based count of completed packets, 0-based packet number of current packet
    LONGLONG currentPacket = m_llPacketCounter;
    // LiveVoice: read once, here (see GetReadPacket).
    ULONG ulNotifications = m_ulNotificationsPerBuffer;
    ULONG ulBufferSize = m_ulDmaBufferSize;
    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    if (ulNotifications == 0 || ulBufferSize == 0)
    {
        return STATUS_NOT_SUPPORTED;
    }

    // If not running, the current packet hasn't actually started transfering so OS should be writing
    // to the current packet. If running, then the current packing is already transfering to hardware
    // so the OS should write the packet after the current packet.
    ULONG expectedPacket = LODWORD(currentPacket);
    if (m_KsState == KSSTATE_RUN)
    {
        expectedPacket++;
    }

    // Check if OS PacketNumber is behind or too far ahead of current packet
    LONG deltaFromExpectedPacket = PacketNumber - expectedPacket;   // Modulo arithemetic
    if (deltaFromExpectedPacket < 0)
    {
        return STATUS_DATA_LATE_ERROR;
    }
    else if (deltaFromExpectedPacket > 0)
    {
        return STATUS_DATA_OVERRUN;
    }

    ULONG packetSize = (ulBufferSize / ulNotifications);
    ULONG packetIndex = PacketNumber % ulNotifications;
    ULONG ulCurrentWritePosition = packetIndex * packetSize;

    // Check if EOS flag was passed
    if (Flags & KSSTREAM_HEADER_OPTIONSF_ENDOFSTREAM)
    {
        return STATUS_INVALID_PARAMETER;
    }
    else
    {
        m_ulLastOsWritePacket = PacketNumber;

        // This function sets the current write position to the specified byte in the DMA buffer.
        // Will check if the write position is smaller than the DMA buffer size.
        // Will not return an error when the passed in parameter is 0.
        // Will also check if this function was called with the same write position(in event mode only)
        // Underruning will also be checked via timer mechanism
        KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);
        ntStatus = SetCurrentWritePositionInternal(ulCurrentWritePosition);
        KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);
    }

    if (!NT_SUCCESS(ntStatus))
    {
        m_ulLastOsWritePacket = oldLastOsWritePacket;
    }

    return ntStatus;
}

//=============================================================================
#pragma code_seg()
_IRQL_requires_max_(PASSIVE_LEVEL)
NTSTATUS CMiniportWaveRTStream::GetOutputStreamPresentationPosition
(
    _Out_ KSAUDIO_PRESENTATION_POSITION *pPresentationPosition
)
{
    ASSERT (pPresentationPosition);
    
    // The call must be from event driven mode
    if(m_ulNotificationsPerBuffer == 0)
    {
        return STATUS_NOT_SUPPORTED;
    }
    
    return GetPresentationPosition(pPresentationPosition);
}

//=============================================================================
#pragma code_seg()
_IRQL_requires_max_(PASSIVE_LEVEL)
NTSTATUS CMiniportWaveRTStream::GetPacketCount
(
    _Out_ ULONG *pPacketCount
)
{
    ASSERT(pPacketCount);

    // The call must be from event driven mode
    if(m_ulNotificationsPerBuffer == 0)
    {
        return STATUS_NOT_SUPPORTED;
    }
    
    KIRQL oldIrql;
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);

    if (m_KsState == KSSTATE_RUN)
    {
        // Get the current time and update simulated position.
        LARGE_INTEGER ilQPC = KeQueryPerformanceCounter(NULL);
        UpdatePosition(ilQPC);
    }

    *pPacketCount = LODWORD(m_llPacketCounter);
    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);

    return STATUS_SUCCESS;
}

//linear and presentation positions
#pragma code_seg()
NTSTATUS CMiniportWaveRTStream::GetPositions(
    _Out_opt_  ULONGLONG* _pullLinearBufferPosition,
    _Out_opt_  ULONGLONG* _pullPresentationPosition,
    _Out_opt_  LARGE_INTEGER* _pliQPCTime
)
{
    DPF_ENTER(("[CMiniportWaveRTStream::GetPositions]"));

    NTSTATUS        ntStatus;
    LARGE_INTEGER   ilQPC;
    KIRQL           oldIrql;

    // Update *_pullLinearBufferPosition with the the number of bytes fetched from waveRT ever since a stream got set into RUN
    // state.
    // Once the stream is set to STOP state, any further read on this call would return zero.

    //
    // Get the current time and update position.
    //
    KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);
    ilQPC = KeQueryPerformanceCounter(NULL);
    if (m_KsState == KSSTATE_RUN)
    {
        UpdatePosition(ilQPC);
    }
    if (_pullLinearBufferPosition)
    {
        *_pullLinearBufferPosition = m_ullLinearPosition;
    }
    if (_pullPresentationPosition)
    {
        *_pullPresentationPosition = m_ullPresentationPosition;
    }
    KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);
    if (_pliQPCTime)
    {
        *_pliQPCTime = ilQPC;
    }

    ntStatus = STATUS_SUCCESS;

    return ntStatus;
}

NTSTATUS CMiniportWaveRTStream::GetPresentationPosition(_Out_  KSAUDIO_PRESENTATION_POSITION* _pPresentationPosition)
{
    ASSERT(_pPresentationPosition);
    LARGE_INTEGER timeStamp;

    DPF_ENTER(("[CMiniportWaveRTStream::GetPresentationPosition]"));

    ULONGLONG ullLinearPosition = { 0 };
    ULONGLONG ullPresentationPosition = { 0 };
    NTSTATUS status = STATUS_SUCCESS;

    status = GetPositions(&ullLinearPosition, &ullPresentationPosition, &timeStamp);
    if (!NT_SUCCESS(status))
    {
        return status;
    }

    _pPresentationPosition->u64PositionInBlocks = ullPresentationPosition * m_pWfExt->Format.nSamplesPerSec / m_pWfExt->Format.nAvgBytesPerSec;
    _pPresentationPosition->u64QPCPosition = (UINT64)timeStamp.QuadPart;

    return STATUS_SUCCESS;
}

#pragma code_seg()
NTSTATUS CMiniportWaveRTStream::SetCurrentWritePositionInternal(_In_  ULONG _ulCurrentWritePosition)
{
    DPF_ENTER(("[CMiniportWaveRTStream::SetCurrentWritePositionInternal]"));

    ASSERT(m_bEoSReceived == FALSE);

    if (m_bEoSReceived)
    {
        return STATUS_INVALID_DEVICE_REQUEST;
    }

    if (_ulCurrentWritePosition > m_ulDmaBufferSize)
    {
        return STATUS_INVALID_DEVICE_REQUEST;
    }

    PADAPTERCOMMON pAdapterComm = m_pMiniport->GetAdapterCommObj();

    //Event type: eMINIPORT_SET_WAVERT_BUFFER_WRITE_POSITION
    //Parameter 1: Current linear buffer position    
    //Parameter 2: Previous WaveRtBufferWritePosition that the driver received    
    //Parameter 3: Target WaveRtBufferWritePosition received from portcls
    //Parameter 4: 0
    pAdapterComm->WriteEtwEvent(eMINIPORT_SET_WAVERT_BUFFER_WRITE_POSITION,
        m_ullLinearPosition, // replace with the correct "Current linear buffer position"    
        m_ulCurrentWritePosition,
        _ulCurrentWritePosition, // this is new write position
        0); // always zero

//
// Check for eMINIPORT_GLITCH_REPORT - Same WaveRT buffer write during event driven mode.
//
    if (m_ulNotificationsPerBuffer > 0)
    {
        if (m_ulCurrentWritePosition == _ulCurrentWritePosition)
        {
            //Event type: eMINIPORT_GLITCH_REPORT
            //Parameter 1: Current linear buffer position 
            //Parameter 2: Previous WaveRtBufferWritePosition that the driver received 
            //Parameter 3: Major glitch code: 3: Received same WaveRT buffer twice in a row during event driven mode
            //Parameter 4: Minor code for the glitch cause
            pAdapterComm->WriteEtwEvent(eMINIPORT_GLITCH_REPORT,
                m_ullLinearPosition, // replace with the correct "Current linear buffer position"
                m_ulCurrentWritePosition,
                3, // received same WaveRT buffer twice in a row during event driven mode
                _ulCurrentWritePosition);
        }
    }

    m_ulCurrentWritePosition = _ulCurrentWritePosition;
    InterlockedExchange(&m_IsCurrentWritePositionUpdated, 1);

    return STATUS_SUCCESS;
}

//=============================================================================
#pragma code_seg()
NTSTATUS CMiniportWaveRTStream::SetState
(
    _In_    KSSTATE State_
)
{
    NTSTATUS        ntStatus        = STATUS_SUCCESS;
    KIRQL oldIrql;

    // Spew an event for a pin state change request from portcls
    //Event type: eMINIPORT_PIN_STATE
    switch (State_)
    {
        case KSSTATE_STOP:
            if (m_KsState == KSSTATE_ACQUIRE)
            {
                // Acquire stream resources
            }
            // LiveVoice: the 1 ms timer only stops on PAUSE in the sample, so a
            // RUN to STOP (or ACQUIRE) change left it firing on a stream that
            // had just been reset, over a buffer about to be freed.
            if (m_KsState == KSSTATE_RUN)
            {
                ExCancelTimer(m_pNotificationTimer, NULL);
                KeFlushQueuedDpcs();
            }
            KeAcquireSpinLock(&m_PositionSpinLock, &oldIrql);
            // Reset DMA
            m_llPacketCounter = 0;
            m_ullPlayPosition = 0;
            m_ullWritePosition = 0;
            m_ullLinearPosition = 0;
            m_ullPresentationPosition = 0;
            // LiveVoice: and what UpdatePosition carries over to its next
            // call, which belongs to the run that stopped.
            m_hnsElapsedTimeCarryForward = 0;
            m_byteDisplacementCarryForward = 0;

            // Reset OS read/write positions
            m_ulLastOsReadPacket = ULONG_MAX;
            m_ulCurrentWritePosition = 0;
            m_ulLastOsWritePacket = ULONG_MAX;
            m_bEoSReceived = FALSE;
            m_bLastBufferRendered = FALSE;

            KeReleaseSpinLock(&m_PositionSpinLock, oldIrql);
            break;

        case KSSTATE_ACQUIRE:
            if (m_KsState == KSSTATE_STOP)
            {
                // Acquire stream resources
            }
            if (m_KsState == KSSTATE_RUN)
            {
                ExCancelTimer(m_pNotificationTimer, NULL);
                KeFlushQueuedDpcs();
            }
            break;
            
        case KSSTATE_PAUSE:

            if (m_KsState > KSSTATE_PAUSE)
            {
                //
                // Run -> Pause
                //

                // Pause DMA. LiveVoice: packets are counted from the
                // position, which a pause keeps, so there is no time to
                // carry over to the next run.
                ExCancelTimer(m_pNotificationTimer, NULL);
                KeFlushQueuedDpcs();
            }
            // This call updates the linear buffer and presentation positions.
            GetPositions(NULL, NULL, NULL);
            break;

        case KSSTATE_RUN:
            // LiveVoice: RUN again while running changed nothing in the sample
            // but the start time, which dropped the time since the last tick,
            // and the timer was set again.
            if (m_KsState == KSSTATE_RUN)
            {
                break;
            }

            // LiveVoice: a capture half that starts plays only what is
            // played into the cable from now on.
            if (m_bCapture && m_KsState != KSSTATE_RUN)
            {
                CableRingResetReader(m_ulCable);
            }

            // Start DMA
            LARGE_INTEGER ullPerfCounterTemp;
            ullPerfCounterTemp = KeQueryPerformanceCounter(&m_ullPerformanceCounterFrequency);
            m_ullDmaTimeStamp = KSCONVERT_PERFORMANCE_TIME(m_ullPerformanceCounterFrequency.QuadPart, ullPerfCounterTemp);

            // LiveVoice: every running stream moves on this 1 ms timer
            // (TimerNotifyRT), polling ones too, so a cable moves in 1 ms
            // steps whichever mode its apps use. The sample set it only for
            // event-driven streams: a polling stream's cable then moved
            // only when its app asked for the position, in bursts.
            if (m_ulDmaBufferSize > 0)
            {
                ExSetTimer
                (
                    m_pNotificationTimer,
                    (-1) * HNSTIME_PER_MILLISECOND,
                    HNSTIME_PER_MILLISECOND, // 1 ms 
                    NULL
                 );

            }

            break;
    }

    m_KsState = State_;

    return ntStatus;
}

//=============================================================================
#pragma code_seg("PAGE")
NTSTATUS CMiniportWaveRTStream::SetFormat
(
    _In_    KSDATAFORMAT    *DataFormat_
)
{
    UNREFERENCED_PARAMETER(DataFormat_);

    PAGED_CODE();


    return STATUS_NOT_SUPPORTED;
}

#pragma code_seg()

//=============================================================================
#pragma code_seg()
VOID CMiniportWaveRTStream::UpdatePosition
(
    _In_ LARGE_INTEGER ilQPC
)
{
    // LiveVoice: without a buffer nothing moves (and the position below
    // wraps at its size). SetState starts the timer only with one.
    if (m_ulDmaBufferSize == 0)
    {
        return;
    }

    // Convert ticks to 100ns units.
    LONGLONG  hnsCurrentTime = KSCONVERT_PERFORMANCE_TIME(m_ullPerformanceCounterFrequency.QuadPart, ilQPC);

    // LiveVoice: a caller that read the clock just before SetState(RUN)
    // stamped the start time has a time before that stamp. The difference
    // below then wrapped to about 2^64 and moved the position by 4 GiB
    // (hours of audio) at once; such a time counts as no time passed.
    if ((ULONGLONG)hnsCurrentTime < m_ullDmaTimeStamp)
    {
        hnsCurrentTime = (LONGLONG)m_ullDmaTimeStamp;
    }
    
    // Calculate the time elapsed since the last call to GetPosition() or since the
    // DMA engine started.  Note that the division by 10000 to convert to milliseconds
    // may cause us to lose some of the time, so we will carry the remainder forward 
    // to the next GetPosition() call.
    //
    // LiveVoice: in 64 bits. The sample cut the time to 32 bits before
    // dividing, so a gap of more than 7 minutes (2^32 * 100 ns) between two
    // updates came out as a few seconds or less.
    ULONGLONG hnsElapsed = (ULONGLONG)hnsCurrentTime - m_ullDmaTimeStamp + m_hnsElapsedTimeCarryForward;
    ULONGLONG TimeElapsedInMS = hnsElapsed / 10000;
    
    // Carry forward the remainder of this division so we don't fall behind with our position too much.
    //
    m_hnsElapsedTimeCarryForward = hnsElapsed % 10000;
    
    // Calculate how many bytes in the DMA buffer would have been processed in the elapsed
    // time.  Note that the division by 1000 to convert to milliseconds may cause us to 
    // lose some bytes, so we will carry the remainder forward to the next GetPosition() call.
    //
    // need to divide by 1000 because m_ulDmaMovementRate is average bytes per sec.

    // In 64 bits: rate * ms overflows 32 bits after ~11 s at 32-bit float
    // stereo, which a stream polled rarely can reach.
    ULONGLONG ullBytesTimesThousand = ((ULONGLONG)m_ulDmaMovementRate * TimeElapsedInMS) + m_byteDisplacementCarryForward;
    ULONGLONG ullBytes = ullBytesTimesThousand / 1000;
    // LiveVoice: what moves in one update is at most what fits in ULONG
    // (hours, after a stall); the frames the cable moves are capped far
    // lower (CableTransfer).
    ULONG ByteDisplacement = ullBytes > MAXULONG ? MAXULONG : (ULONG)ullBytes;
    m_byteDisplacementCarryForward = (ULONG)(ullBytesTimesThousand % 1000);

    // Increment presentation position even after last buffer is rendered.
    m_ullPresentationPosition += ByteDisplacement;

    if (m_bCapture)
    {
        // Fill the capture buffer from the cable's ring.
        CableTransfer(ByteDisplacement);
    }
    else
    {

        if (m_bEoSReceived)
        {
            // since EoS flag is set, we'll need to make sure not to read data beyond EOS position.
            // If driver's current position is less than EoS position, then make sure not to read data beyond EoS.
            if (m_ullWritePosition <= m_ulCurrentWritePosition)
            {
                ByteDisplacement = min(ByteDisplacement, m_ulCurrentWritePosition - (ULONG)m_ullWritePosition);
            }
            // If our current position is ahead of EoS position and we'll wrap around after new position then adjust
            // new position if it crosses EoS.
            else if ((m_ullWritePosition + ByteDisplacement) % m_ulDmaBufferSize < m_ullWritePosition)
            {
                if ((m_ullWritePosition + ByteDisplacement) % m_ulDmaBufferSize > m_ulCurrentWritePosition)
                {
                    ByteDisplacement = ByteDisplacement - (((ULONG)m_ullWritePosition + ByteDisplacement) % m_ulDmaBufferSize - m_ulCurrentWritePosition);
                }
            }
        }

        // If the last packet was rendered(read in the sample driver's case), send out an etw event.
        if (m_bEoSReceived && !m_bLastBufferRendered
            && (m_ullWritePosition + ByteDisplacement) % m_ulDmaBufferSize == m_ulCurrentWritePosition)
        {
            m_bLastBufferRendered = TRUE;
        }

        // Pass what was played into the cable's ring.
        CableTransfer(ByteDisplacement);
    }
    
    // Increment the DMA position by the number of bytes displaced since the last
    // call to UpdatePosition() and ensure we properly wrap at buffer length.
    //
    m_ullPlayPosition = m_ullWritePosition =
        (m_ullWritePosition + ByteDisplacement) % m_ulDmaBufferSize;
    
    // m_ullDmaTimeStamp is updated in both GetPostion and GetLinearPosition calls
    // so m_ullLinearPosition needs to be updated accordingly here
    //
    m_ullLinearPosition += ByteDisplacement;
    
    // Update the DMA time stamp for the next call to GetPosition()
    //
    m_ullDmaTimeStamp = hnsCurrentTime;
}

//=============================================================================
#pragma code_seg()
VOID CMiniportWaveRTStream::CableTransfer
(
    _In_ ULONG ByteDisplacement
)
/*++

Routine Description:

  LiveVoice: moves the frames that the DMA position passes in this update
  through the cable. Called from UpdatePosition, under m_PositionSpinLock,
  before m_ullLinearPosition is advanced by ByteDisplacement.

  UpdatePosition may move by a number of bytes that is not a whole number of
  frames, so this works in frames of the linear position: frame k occupies
  bytes [k * nBlockAlign, (k + 1) * nBlockAlign) and is handled once it has
  been passed completely. The DMA buffer is a whole number of frames
  (AllocateBufferWithNotification), so no frame straddles its end.

Arguments:

  ByteDisplacement - # of bytes the position moves by.

--*/
{
    // Frames per call to the ring: 128 frames is 1 KiB of stack, and well
    // under CABLE_RING_MAX_TAKE.
    const ULONG chunkFrames = 128;
    FLOAT       samples[chunkFrames * CABLE_RING_CHANNELS];

    C_ASSERT(128 <= CABLE_RING_MAX_TAKE);

    ULONG blockAlign = m_pWfExt != NULL ? m_pWfExt->Format.nBlockAlign : 0;
    if (m_pDmaBuffer == NULL || m_ulDmaBufferSize == 0 || blockAlign == 0 ||
        m_ulDmaBufferSize % blockAlign != 0)
    {
        return;
    }

    ULONGLONG frame = m_ullLinearPosition / blockAlign;
    ULONGLONG end = (m_ullLinearPosition + ByteDisplacement) / blockAlign;

    // After a stall (the timer held up, the PC paused) the position can jump
    // by many buffers at once. Only the newest buffer's worth of frames is
    // still in the buffer: older ones a render client has overwritten, and a
    // capture client could only get as copies over each other. Copying all
    // of them, as before, repeated old audio into the cable and took time
    // in proportion to the stall at DISPATCH_LEVEL (minutes of audio in one
    // timer callback).
    ULONGLONG bufferFrames = m_ulDmaBufferSize / blockAlign;
    if (end - frame > bufferFrames)
    {
        // LiveVoice: a capture half moves the ring's reader past the frames
        // it drops, or the cable would keep them as extra latency.
        if (m_bCapture)
        {
            CableRingSkip(m_ulCable, end - bufferFrames - frame);
        }
        frame = end - bufferFrames;
    }

    while (frame < end)
    {
        ULONG offset = (ULONG)((frame * blockAlign) % m_ulDmaBufferSize);
        ULONG run = (ULONG)min(end - frame, (ULONGLONG)chunkFrames);
        run = min(run, (m_ulDmaBufferSize - offset) / blockAlign);

        if (m_bCapture)
        {
            CableRingPull(m_ulCable, samples, run, (ULONG)min(end - frame - run, (ULONGLONG)MAXULONG));
            CableEncode(samples, m_ulCableFormat, m_pDmaBuffer + offset, run);
        }
        else
        {
            if (m_bCopyProtected)
            {
                RtlZeroMemory(samples, sizeof(FLOAT) * run * CABLE_RING_CHANNELS);
            }
            else
            {
                CableDecode(m_pDmaBuffer + offset, m_ulCableFormat, samples, run);
            }
            CableRingPush(m_ulCable, samples, run);
        }

        frame += run;
    }
}

//=============================================================================
#pragma code_seg("PAGE")
STDMETHODIMP_(NTSTATUS) 
CMiniportWaveRTStream::SetContentId
(
    _In_  ULONG                   contentId,
    _In_  PCDRMRIGHTS             drmRights
)
/*++

Routine Description:

  Sets DRM content Id for this stream. Also updates the Mixed content Id.

Arguments:

  contentId - new content id

  drmRights - rights for this stream.

Return Value:

  NT status code.

--*/
{
    PAGED_CODE();

    DPF_ENTER(("[CMiniportWaveRT::SetContentId]"));

    NTSTATUS    ntStatus;
    // LiveVoice: the id to go back to is the stream's current one. The sample
    // kept the new one here, so a refused id stayed on the stream and went
    // into every later mix of the streams' rights (UpdateDrmRights).
    ULONG       ulOldContentId = m_ulContentId;

    m_ulContentId = contentId;

    //
    // Miniport should create a mixed DrmRights.
    //
    ntStatus = m_pMiniport->UpdateDrmRights();

    //
    // Restore the passed-in content Id.
    //
    if (!NT_SUCCESS(ntStatus))
    {
        m_ulContentId = ulOldContentId;
    }

    //
    // LiveVoice: a cable makes what is played into it recordable, so content
    // marked copy-protected goes through as silence. Protection is never
    // lifted by an id that was refused.
    //
    if (drmRights->CopyProtect)
    {
        m_bCopyProtected = TRUE;
    }
    else if (NT_SUCCESS(ntStatus))
    {
        m_bCopyProtected = FALSE;
    }

    //
    // From MSDN:
    //
    // This sample doesn't forward protected content, but if your driver uses 
    // lower layer drivers or a different stack to properly work, please see the 
    // following info from MSDN:
    //
    // "Before allowing protected content to flow through a data path, the system
    // verifies that the data path is secure. To do so, the system authenticates
    // each module in the data path beginning at the upstream end of the data path
    // and moving downstream. As each module is authenticated, that module gives
    // the system information about the next module in the data path so that it
    // can also be authenticated. To be successfully authenticated, a module's 
    // binary file must be signed as DRM-compliant.
    //
    // Two adjacent modules in the data path can communicate with each other in 
    // one of several ways. If the upstream module calls the downstream module 
    // through IoCallDriver, the downstream module is part of a WDM driver. In 
    // this case, the upstream module calls the DrmForwardContentToDeviceObject
    // function to provide the system with the device object representing the 
    // downstream module. (If the two modules communicate through the downstream
    // module's COM interface or content handlers, the upstream module calls 
    // DrmForwardContentToInterface or DrmAddContentHandlers instead.)
    //
    // DrmForwardContentToDeviceObject performs the same function as 
    // PcForwardContentToDeviceObject and IDrmPort2::ForwardContentToDeviceObject." 
    //
    // Other supported DRM DDIs for down-level module validation are: 
    // DrmForwardContentToInterfaces and DrmAddContentHandlers.
    //
    // For more information, see MSDN's DRM Functions and Interfaces.
    //

    return ntStatus;
} // SetContentId

//=============================================================================
#pragma code_seg()
void
TimerNotifyRT
(
    _In_      PEX_TIMER    Timer,
    _In_opt_  PVOID        DeferredContext
)
{
    LARGE_INTEGER qpc;
    LARGE_INTEGER qpcFrequency;
    BOOL bufferCompleted = FALSE;

    UNREFERENCED_PARAMETER(Timer);

    _IRQL_limited_to_(DISPATCH_LEVEL);

    CMiniportWaveRTStream* _this = (CMiniportWaveRTStream*)DeferredContext;
    
    if (NULL == _this)
    {
        return;
    }

    KIRQL oldIrql;
    KeAcquireSpinLock(&_this->m_PositionSpinLock, &oldIrql);

    // LiveVoice: a tick that was already queued when the stream left RUN
    // moves nothing.
    if (_this->m_KsState != KSSTATE_RUN)
    {
        goto End;
    }

    qpc = KeQueryPerformanceCounter(&qpcFrequency);

    // LiveVoice: move the position (and so the cable's audio) on every 1 ms
    // tick, not only once per packet: then both halves of a cable move in
    // 1 ms steps whatever packet sizes their clients use, and the ring's
    // 20 ms margin covers them (cablerule.h).
    _this->UpdatePosition(qpc);

    // LiveVoice: a packet is complete once the position has moved past its
    // end. The sample counted packets in whole milliseconds of time instead,
    // which runs ahead of the data when a packet isn't a whole number of
    // them (512 frames is 10.67 ms), and early after a stop and a restart.
    // A late tick can finish two short packets at once, and sets the event
    // only once: a capture client then gets the newest packet, a render
    // client gets STATUS_DATA_LATE_ERROR from SetWritePacket and reads the
    // count again.
    if (_this->m_ulNotificationsPerBuffer > 0)
    {
        ULONG    packetSize = _this->m_ulDmaBufferSize / _this->m_ulNotificationsPerBuffer;
        LONGLONG completed = packetSize > 0 ? (LONGLONG)(_this->m_ullLinearPosition / packetSize) : 0;

        if (completed > _this->m_llPacketCounter)
        {
            _this->m_llPacketCounter = completed;
            bufferCompleted = TRUE;
        }
    }

    if (!bufferCompleted && !_this->m_bEoSReceived)
    {
        goto End;
    }

    if (_this->m_KsState != KSSTATE_RUN)
    {
        goto End;
    }
    
    PADAPTERCOMMON  pAdapterComm = _this->m_pMiniport->GetAdapterCommObj();

    // Simple buffer underrun detection. LiveVoice: render streams only. A
    // capture stream never writes a position (only SetWritePacket does), so
    // the sample's test reported an underrun at every packet of every
    // running capture stream, about 100 events a second to the ETW log.
    if (!_this->m_bCapture && !_this->IsCurrentWaveRTWritePositionUpdated() && !_this->m_bEoSReceived)
    {
        //Event type: eMINIPORT_GLITCH_REPORT
        //Parameter 1: Current linear buffer position 
        //Parameter 2: Previous WaveRtBufferWritePosition that the driver received 
        //Parameter 3: Major glitch code: 1:WaveRT buffer is underrun
        //Parameter 4: Minor code for the glitch cause
        pAdapterComm->WriteEtwEvent(eMINIPORT_GLITCH_REPORT, 
                                    _this->m_ullLinearPosition,
                                    _this->GetCurrentWaveRTWritePosition(),
                                    1,      // WaveRT buffer is underrun
                                    0); 
    }

    // Send buffer completion event if either of the following is true
    // 1. Driver consumed a complete buffer for this stream
    // 2. Driver consumed a partial buffer containing EoS for this stream

    if (!IsListEmpty(&_this->m_NotificationList) && 
        (bufferCompleted || _this->m_bLastBufferRendered))
    {
        PLIST_ENTRY leCurrent = _this->m_NotificationList.Flink;
        while (leCurrent != &_this->m_NotificationList)
        {
            NotificationListEntry* nleCurrent = CONTAINING_RECORD( leCurrent, NotificationListEntry, ListEntry);
            KeSetEvent(nleCurrent->NotificationEvent, 0, 0);

            leCurrent = leCurrent->Flink;
        }
    }

    if (_this->m_bLastBufferRendered)
    {
        ExCancelTimer(_this->m_pNotificationTimer, NULL);
    }

End:
    KeReleaseSpinLock(&_this->m_PositionSpinLock, oldIrql);
    return;
}
//=============================================================================

