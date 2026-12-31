cmake_minimum_required(VERSION 3.22.1)
project(starry_dsp LANGUAGES C CXX)

# Reuse the production app's StarryStream DSP core and kissfft sources so the POC
# exercises the same code that will be wired into app/src/main/cpp/sing.
set(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../..")
set(SING_DIR "${REPO_ROOT}/app/src/main/cpp/sing")
set(KISSFFT_DIR "${SING_DIR}/kissfft")

add_library(starry_dsp SHARED
    starry_jni.cpp
    ${SING_DIR}/starry_stream_dsp.cpp
    ${KISSFFT_DIR}/kiss_fft.c
    ${KISSFFT_DIR}/kiss_fftr.c)
target_include_directories(starry_dsp PRIVATE ${SING_DIR} ${KISSFFT_DIR})
target_compile_features(starry_dsp PRIVATE cxx_std_17)
target_compile_options(starry_dsp PRIVATE
    -O3 -ffast-math -fvisibility=hidden -fdata-sections -ffunction-sections)
target_link_options(starry_dsp PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
set_target_properties(starry_dsp PROPERTIES
    CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN YES)
