/*
 * ChartuneWalk-Bridging-Header.h
 *
 * The single bridge between Swift and libctune. Only the pure-C
 * public interface is imported; no C++ type ever crosses into Swift.
 *
 * Xcode setup (see README.md in this directory):
 *   - Build Settings > Swift Compiler - General >
 *     Objective-C Bridging Header =
 *     $(SRCROOT)/ChartuneWalk-Bridging-Header.h
 *   - Build Settings > Search Paths > Header Search Paths +=
 *     $(SRCROOT)/../../core/libctune/include
 *     (so the import below resolves to the canonical ctune_api.h)
 *   - Link the libctune static library built for the target
 *     architecture (see README.md for the CMake invocation).
 */
#ifndef ChartuneWalk_Bridging_Header_h
#define ChartuneWalk_Bridging_Header_h

#import "ctune_api.h"

#endif /* ChartuneWalk_Bridging_Header_h */
