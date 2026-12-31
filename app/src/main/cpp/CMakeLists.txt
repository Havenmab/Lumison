cmake_minimum_required(VERSION 3.22.1)

project(meilox_native LANGUAGES C CXX)

find_package(oboe REQUIRED CONFIG)
add_library(native_audio_output SHARED native_audio_output.cpp)
target_compile_features(native_audio_output PRIVATE cxx_std_17)
target_compile_options(native_audio_output PRIVATE -O3 -fvisibility=hidden)
target_link_libraries(native_audio_output oboe::oboe)

# StarryStream v1 streaming STFT / iSTFT front/back end (44.1 kHz stereo).
# The model runs in LiteRT / TFLite on the Kotlin side; this library only owns
# the deterministic STFT / overlap-add contract around it.
add_library(starry_stream_dsp SHARED
    sing/starry_stream_dsp.cpp
    sing/starry_stream_jni.cpp
    sing/kissfft/kiss_fft.c
    sing/kissfft/kiss_fftr.c)
target_include_directories(starry_stream_dsp PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/sing
    ${CMAKE_CURRENT_SOURCE_DIR}/sing/kissfft)
target_compile_features(starry_stream_dsp PRIVATE cxx_std_17)
target_compile_options(starry_stream_dsp PRIVATE
    -O3 -ffast-math -fvisibility=hidden -fdata-sections -ffunction-sections)
target_link_options(starry_stream_dsp PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
set_target_properties(starry_stream_dsp PROPERTIES
    CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN YES)
add_custom_command(TARGET starry_stream_dsp POST_BUILD
    COMMAND ${CMAKE_STRIP} --strip-unneeded $<TARGET_FILE:starry_stream_dsp>)
