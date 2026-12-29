/* Both Oboe and miniaudio playback need the same stem decoders.
 * Use the Vorbis decoder shipped in the miniaudio distribution. */
#define STB_VORBIS_HEADER_ONLY
#include "extras/stb_vorbis.c"
#define MINIAUDIO_IMPLEMENTATION
#include "miniaudio.h"
#undef STB_VORBIS_HEADER_ONLY
#include "extras/stb_vorbis.c"
