cmake_minimum_required(VERSION 3.24)
project(koma LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Debug and Release APKs run inference at full native speed (-O3 -DNDEBUG)
# with dead-section elimination to keep native .so footprint lean.
foreach(flag_var CMAKE_C_FLAGS_DEBUG CMAKE_CXX_FLAGS_DEBUG CMAKE_C_FLAGS_RELEASE CMAKE_CXX_FLAGS_RELEASE CMAKE_C_FLAGS_RELWITHDEBINFO CMAKE_CXX_FLAGS_RELWITHDEBINFO)
    string(REGEX REPLACE "-O[0-2gsz]" "" ${flag_var} "${${flag_var}}")
    set(${flag_var} "${${flag_var}} -O3 -DNDEBUG" CACHE STRING "" FORCE)
endforeach()
add_compile_options(-O3 -ffunction-sections -fdata-sections)
add_compile_definitions(NDEBUG)
add_link_options(-Wl,--gc-sections)

# Ensure GGML_BACKEND_DL MODULE libraries (.so) are placed in AGP's packaged jniLibs output dir.
if(DEFINED CMAKE_LIBRARY_OUTPUT_DIRECTORY AND NOT "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}" STREQUAL "")
    set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
endif()

include(FetchContent)

get_filename_component(cache "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.gradle/koma" ABSOLUTE)
file(MAKE_DIRECTORY "${cache}")

function(koma_fetch_cached out_var filename url algo expected_hash)
    set(archive "${cache}/${filename}")
    file(LOCK "${cache}/fetch.lock" GUARD FILE TIMEOUT 900)
    set(actual "")
    if(EXISTS "${archive}")
        file(${algo} "${archive}" actual)
    endif()
    if(NOT "${actual}" STREQUAL "${expected_hash}")
        file(DOWNLOAD "${url}" "${archive}"
            EXPECTED_HASH ${algo}=${expected_hash}
            TLS_VERIFY ON SHOW_PROGRESS)
    endif()
    file(LOCK "${cache}/fetch.lock" RELEASE)
    set(${out_var} "${archive}" PARENT_SCOPE)
endfunction()

# Pin llama.cpp v1.1.1 (2026-12-04): Qwen3.5, Hunyuan-dense (Hy-MT2/3), Gemma 4, KleidiAI v1.32.0, Adreno OpenCL.
set(llama_rev 1579b02545274244eb159d204218d8dfab37baf0)
set(llama_sha256 4dbb399c78926173db017bf6305c2293193d6701def327ecb886790ec8016862)
koma_fetch_cached(llama_archive
    "llama-${llama_rev}.tar.gz"
    "https://codeload.github.com/ggml-org/llama.cpp/tar.gz/${llama_rev}"
    SHA256 "${llama_sha256}")

# Pre-cache Arm KleidiAI v1.32.0 (matches llama.cpp v1.1.1 ggml-cpu/CMakeLists.txt) so FetchContent is offline-safe.
set(kleidiai_tag v1.32.0)
set(kleidiai_md5 05f1953428ffe8e8c7f585dc6d508887)
koma_fetch_cached(kleidiai_archive
    "kleidiai-${kleidiai_tag}-src.tar.gz"
    "https://github.com/ARM-software/kleidiai/releases/download/${kleidiai_tag}/kleidiai-${kleidiai_tag}-src.tar.gz"
    MD5 "${kleidiai_md5}")

foreach(flag LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES
        LLAMA_BUILD_SERVER LLAMA_BUILD_COMMON LLAMA_OPENSSL
        GGML_NATIVE GGML_OPENMP GGML_LLAMAFILE
        GGML_AVX GGML_AVX2 GGML_BMI2 GGML_FMA GGML_F16C)
    set(${flag} OFF CACHE BOOL "" FORCE)
endforeach()

set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "" CACHE STRING "" FORCE)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_SYSTEM_ARCH "ARM" CACHE STRING "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    FetchContent_Declare(kleidiai
        URL "${kleidiai_archive}"
        URL_HASH MD5=${kleidiai_md5}
        DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
else()
    set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
    set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
endif()

# Optional dynamic Adreno OpenCL backend (libggml-opencl.so).
# Links against a build-only libOpenCL.so stub (NOT packaged into APK) so devices with /vendor/lib64/libOpenCL.so
# (e.g. Xiaomi 13 Adreno 740) get GPU acceleration while devices without it gracefully skip OpenCL at runtime.
option(KOMA_OPENCL "Build dynamic Adreno OpenCL backend module" ON)
set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
if(KOMA_OPENCL AND ANDROID_ABI STREQUAL "arm64-v8a")
    find_package(Python3 COMPONENTS Interpreter QUIET)
    if(Python3_FOUND)
        set(ocl_tag v2026.05.29)
        koma_fetch_cached(ocl_headers_archive
            "opencl-headers-${ocl_tag}.tar.gz"
            "https://github.com/KhronosGroup/OpenCL-Headers/archive/refs/tags/${ocl_tag}.tar.gz"
            SHA256 "d9e6c48357de5002da11ce45de600e0c3ffe6ab4f628a3b9fe2b38603161658a")
        koma_fetch_cached(ocl_icd_archive
            "opencl-icd-loader-${ocl_tag}.tar.gz"
            "https://github.com/KhronosGroup/OpenCL-ICD-Loader/archive/refs/tags/${ocl_tag}.tar.gz"
            SHA256 "48fd0c5181db7cd046f4f731d5955694892e10998d49d09ee0d997e7e04fd939")

        set(OPENCL_HEADERS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
        set(OPENCL_HEADERS_BUILD_CXX_TESTS OFF CACHE BOOL "" FORCE)
        FetchContent_Declare(opencl_headers
            URL "${ocl_headers_archive}"
            URL_HASH SHA256=d9e6c48357de5002da11ce45de600e0c3ffe6ab4f628a3b9fe2b38603161658a
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
        FetchContent_MakeAvailable(opencl_headers)

        set(OPENCL_ICD_LOADER_HEADERS_DIR "${opencl_headers_SOURCE_DIR}" CACHE PATH "" FORCE)
        set(OPENCL_ICD_LOADER_BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
        set(OPENCL_ICD_LOADER_BUILD_TESTING OFF CACHE BOOL "" FORCE)
        set(ENABLE_OPENCL_LAYERS OFF CACHE BOOL "" FORCE)
        FetchContent_Declare(opencl_icd_loader
            URL "${ocl_icd_archive}"
            URL_HASH SHA256=48fd0c5181db7cd046f4f731d5955694892e10998d49d09ee0d997e7e04fd939
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
        FetchContent_MakeAvailable(opencl_icd_loader)

        # Keep build-time libOpenCL.so stub outside AGP's packaged CMAKE_LIBRARY_OUTPUT_DIRECTORY!
        set(ocl_stub_dir "${CMAKE_CURRENT_BINARY_DIR}/opencl_stub")
        set_target_properties(OpenCL PROPERTIES
            LIBRARY_OUTPUT_DIRECTORY "${ocl_stub_dir}"
            RUNTIME_OUTPUT_DIRECTORY "${ocl_stub_dir}"
            ARCHIVE_OUTPUT_DIRECTORY "${ocl_stub_dir}"
            VERSION ""
            SOVERSION "")

        set(ocl_cmake_dir "${CMAKE_CURRENT_BINARY_DIR}/cmake_modules")
        file(MAKE_DIRECTORY "${ocl_cmake_dir}")
        file(WRITE "${ocl_cmake_dir}/FindOpenCL.cmake"
            "set(OpenCL_FOUND TRUE)\n"
            "set(OpenCL_INCLUDE_DIRS \"${opencl_headers_SOURCE_DIR}\")\n"
            "set(OpenCL_LIBRARIES OpenCL)\n"
            "if(NOT TARGET OpenCL::OpenCL)\n"
            "    add_library(OpenCL::OpenCL ALIAS OpenCL)\n"
            "endif()\n")
        list(PREPEND CMAKE_MODULE_PATH "${ocl_cmake_dir}")

        set(GGML_OPENCL ON CACHE BOOL "" FORCE)
        set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
        set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
        set(GGML_OPENCL_USE_ADRENO_BIN_KERNELS OFF CACHE BOOL "" FORCE)
    else()
        message(STATUS "Python3 not found; building without optional Adreno OpenCL module")
    endif()
endif()

FetchContent_Declare(llama_src
    URL "${llama_archive}"
    URL_HASH SHA256=${llama_sha256}
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
FetchContent_MakeAvailable(llama_src)

add_library(koma_llama SHARED bridge.cpp)
target_link_libraries(koma_llama PRIVATE llama ggml android log dl)
target_link_options(koma_llama PRIVATE "-Wl,--exclude-libs,ALL")
