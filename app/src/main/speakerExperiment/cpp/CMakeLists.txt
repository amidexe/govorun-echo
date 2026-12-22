cmake_minimum_required(VERSION 3.22)
project(echo_voice LANGUAGES C CXX)
include(FetchContent)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
add_compile_options(-ffile-prefix-map=${CMAKE_BINARY_DIR}=build -ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=voice)
set_property(GLOBAL PROPERTY JOB_POOLS voice_compile=3)
set(CMAKE_JOB_POOL_COMPILE voice_compile)

# The speaker model needs only these CPU layers. Compile for the arm64 baseline,
# using a single thread and FP32 both on older and newer phones.
foreach(opt DISABLE_EXCEPTION BUILD_TOOLS BUILD_EXAMPLES BUILD_BENCHMARK BUILD_TESTS C_API PIXEL INT8 BF16
            STDIO PLATFORM_API VULKAN OPENMP THREADS ARM82 ARM82DOT ARM82FP16FML ARM84BF16
            ARM84I8MM ARM86SVE ARM86SVE2 RUNTIME_CPU)
    set(NCNN_${opt} OFF CACHE BOOL "" FORCE)
endforeach()
FetchContent_Declare(ncnn
    URL https://codeload.github.com/Tencent/ncnn/tar.gz/refs/tags/20261020
    URL_HASH SHA256=968d8d8e65ccadc803322f8238736176e0f9c929fcf484895f58a63e6b227127)
FetchContent_Declare(knf
    URL https://codeload.github.com/csukuangfj/kaldi-native-fbank/tar.gz/refs/tags/v1.24.0
    URL_HASH SHA256=ac3dd6f752a26833bbd64039ef2e96c3bbbc3499f34e97436523fac755aff6f9)
FetchContent_Declare(kissfft
    URL https://codeload.github.com/mborgerding/kissfft/zip/febd4caeed32e33ad8b2e0bb5ea77542c40f18ec
    URL_HASH SHA256=497103e664168ebe39580b757adbe616f6cf85a16572af581ca7bc42d0ab13fd)
foreach(dep ncnn knf kissfft)
    FetchContent_GetProperties(${dep})
    if(NOT ${dep}_POPULATED)
        FetchContent_Populate(${dep})
    endif()
endforeach()

set(operators input convolution clip relu sigmoid slice split concat tanh binaryop packing
              crop cast padding gemm flatten innerproduct reshape bias)
file(STRINGS "${ncnn_SOURCE_DIR}/src/CMakeLists.txt" layer_lines REGEX "^ncnn_add_layer")
foreach(line IN LISTS layer_lines)
    string(REGEX REPLACE "^ncnn_add_layer\\(([a-zA-Z0-9_]+).*" "\\1" layer "${line}")
    string(TOLOWER "${layer}" layer)
    if(NOT layer IN_LIST operators)
        set(WITH_LAYER_${layer} OFF CACHE BOOL "" FORCE)
    endif()
endforeach()
add_subdirectory("${ncnn_SOURCE_DIR}" "${ncnn_BINARY_DIR}" EXCLUDE_FROM_ALL)
set(knf "${knf_SOURCE_DIR}/kaldi-native-fbank/csrc")
add_library(echo_voice SHARED speaker.cpp
    ${kissfft_SOURCE_DIR}/kiss_fft.c ${kissfft_SOURCE_DIR}/kiss_fftr.c
    ${knf}/feature-fbank.cc ${knf}/feature-window.cc ${knf}/mel-computations.cc
    ${knf}/kaldi-math.cc ${knf}/feature-functions.cc ${knf}/rfft.cc)
target_include_directories(echo_voice PRIVATE ${knf_SOURCE_DIR} ${kissfft_SOURCE_DIR})
target_compile_options(echo_voice PRIVATE $<$<COMPILE_LANGUAGE:CXX>:-fno-rtti>)
target_link_options(echo_voice PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
target_link_libraries(echo_voice PRIVATE ncnn log)
