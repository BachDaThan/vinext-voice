# espeak-ng JNI bridge — built ONLY under `gradle -PwithEspeakNg` (the app
# module wires this file as externalNativeBuild solely when the flag is set).
#
# Vendoring (one-time, GPL-3 source — never bundled in the plain flavor):
#   cd android/app/src/espeak/cpp
#   git clone --depth 1 https://github.com/espeak-ng/espeak-ng espeak-ng
cmake_minimum_required(VERSION 3.22.1)
project(vinext_espeak LANGUAGES C CXX)

# Upstream options: static lib, no tests, and skip intonation compilation
# (cross-compile: there is no host espeak-ng binary in the NDK build; the
# runtime espeak-ng-data provisioning is documented in android/README.md).
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ENABLE_TESTS OFF CACHE BOOL "" FORCE)
set(COMPILE_INTONATIONS OFF CACHE BOOL "" FORCE)

add_subdirectory(espeak-ng)

add_library(vinext_espeak SHARED espeak_ng_jni.cpp)
target_compile_features(vinext_espeak PRIVATE cxx_std_17)
# espeak-include carries the public include dirs (espeak-ng/speak_lib.h);
# espeak-ng is the static library target defined in espeak-ng/src.
target_link_libraries(vinext_espeak PRIVATE espeak-ng espeak-include)
