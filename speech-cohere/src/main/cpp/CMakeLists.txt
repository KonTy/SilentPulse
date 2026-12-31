cmake_minimum_required(VERSION 3.22.1)
project(silentpulse_cohere C CXX)

set(CMAKE_CXX_STANDARD 17)
get_filename_component(ROOT "${CMAKE_SOURCE_DIR}/../../../.." ABSOLUTE)

# ggml embeds __FILE__ in its assertions. Fixed prefixes keep the library independent of where it was built.
add_compile_options(
    "-ffile-prefix-map=${ROOT}=."
    "-ffile-prefix-map=${CMAKE_BINARY_DIR}=build"
    # Several times faster than plain ARMv8. CohereModel.isSupported checks for these.
    -march=armv8.2-a+dotprod+fp16
)

set(TRANSCRIBE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_USE_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
# transcribe.cpp looks for its headers relative to the top-level project
include_directories("${ROOT}/transcribe_cpp/include")
add_subdirectory("${ROOT}/transcribe_cpp" transcribe EXCLUDE_FROM_ALL)

add_library(cohere_silentpulse SHARED jni.cpp)
target_link_libraries(cohere_silentpulse PRIVATE transcribe)
# whisper.cpp's ggml is loaded in the same process, so nothing but the JNI functions may be visible
target_compile_options(cohere_silentpulse PRIVATE -fvisibility=hidden)
target_link_options(cohere_silentpulse PRIVATE
    -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,-z,max-page-size=16384)
