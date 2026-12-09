#include "media/NativeMetadataProbe.h"

#include "media/NativeFfmpegDemuxer.h"

namespace flowcut {

NativeMediaMetadataResult NativeMetadataProbe::probeFromFd(int fd, int64_t length) {
    NativeMediaMetadataResult result;
    if (fd < 0) return result;

    NativeFfmpegDemuxer demuxer;
    if (!demuxer.openFromFd(fd, length, /* fastProbe= */ true)) {
        return result;
    }

    const NativeDemuxerStreamInfo& info = demuxer.streamInfo();
    result.valid = info.valid;
    result.width = info.width;
    result.height = info.height;
    result.durationUs = info.durationUs;
    result.fps = info.avgFps;
    result.rotation = info.rotationDegrees;
    result.videoCodec = !info.videoMimeType.empty() ? info.videoMimeType : info.videoCodecName;
    result.audioSampleRate = info.audioSampleRate;
    result.audioChannels = info.audioChannels;
    result.hasAudio = info.hasAudio;
    result.usedFfmpeg = true;
    return result;
}

} // namespace flowcut
