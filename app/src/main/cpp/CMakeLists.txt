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

# Universal Android GPU backend via Vulkan (libggml-vulkan.so): accelerates GGUF models
# (PLaMo-3 2B, Hy-MT3 1.8B/7B) on ARM Mali (Pixel Tensor), Immortalis, Xclipse, and Adreno GPUs.
option(KOMA_VULKAN "Build dynamic Vulkan GPU backend module" ON)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
if(KOMA_VULKAN AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(_koma_glslc "")
    if(DEFINED ANDROID_NDK)
        file(GLOB _koma_glslc_candidates
            "${ANDROID_NDK}/shader-tools/*/glslc.exe"
            "${ANDROID_NDK}/shader-tools/*/glslc")
        if(_koma_glslc_candidates)
            list(GET _koma_glslc_candidates 0 _koma_glslc)
        endif()
    endif()
    if(NOT _koma_glslc)
        find_program(_koma_glslc NAMES glslc NO_CMAKE_FIND_ROOT_PATH)
    endif()

    set(_koma_host_cc "")
    set(_koma_host_cxx "")
    set(_koma_host_is_mingw FALSE)
    if(DEFINED ENV{KOMA_HOST_CC} AND DEFINED ENV{KOMA_HOST_CXX}
       AND EXISTS "$ENV{KOMA_HOST_CC}" AND EXISTS "$ENV{KOMA_HOST_CXX}")
        file(TO_CMAKE_PATH "$ENV{KOMA_HOST_CC}" _koma_host_cc)
        file(TO_CMAKE_PATH "$ENV{KOMA_HOST_CXX}" _koma_host_cxx)
        if(_koma_host_cxx MATCHES "mingw|w64devkit")
            set(_koma_host_is_mingw TRUE)
        endif()
    elseif(CMAKE_HOST_WIN32)
        set(_koma_win_bins "")
        if(DEFINED ENV{USERPROFILE})
            file(TO_CMAKE_PATH "$ENV{USERPROFILE}/.tools/w64devkit/bin" _koma_u_w64)
            list(APPEND _koma_win_bins "${_koma_u_w64}")
        endif()
        list(APPEND _koma_win_bins
            "E:/Projects/.tools/w64devkit/bin"
            "C:/w64devkit/bin"
            "C:/msys64/ucrt64/bin"
            "C:/msys64/mingw64/bin")
        foreach(_bin IN LISTS _koma_win_bins)
            if(EXISTS "${_bin}/gcc.exe" AND EXISTS "${_bin}/g++.exe")
                set(_koma_host_cc "${_bin}/gcc.exe")
                set(_koma_host_cxx "${_bin}/g++.exe")
                set(_koma_host_is_mingw TRUE)
                break()
            endif()
        endforeach()
        if(NOT _koma_host_cxx)
            find_program(_koma_host_cc NAMES clang cl NO_CMAKE_FIND_ROOT_PATH)
            find_program(_koma_host_cxx NAMES clang++ cl NO_CMAKE_FIND_ROOT_PATH)
        endif()
    else()
        find_program(_koma_host_cc NAMES clang gcc NO_CMAKE_FIND_ROOT_PATH)
        find_program(_koma_host_cxx NAMES clang++ g++ NO_CMAKE_FIND_ROOT_PATH)
    endif()

    # Vulkan 1.1 symbols (vkGetPhysicalDeviceFeatures2, etc.) entered Android's libvulkan.so at API 29.
    # Because libggml-vulkan.so is dynamically dlopen'd (GGML_BACKEND_DL), linking against API 29 stub
    # enables Vulkan 1.1-1.3 on Android 10+ while safely failing dlopen and falling back to CPU on API 26-28.
    set(_koma_vulkan_lib "")
    if(EXISTS "${CMAKE_SYSROOT}/usr/lib/aarch64-linux-android/29/libvulkan.so")
        set(_koma_vulkan_lib "${CMAKE_SYSROOT}/usr/lib/aarch64-linux-android/29/libvulkan.so")
    else()
        find_library(_koma_vulkan_lib NAMES vulkan)
    endif()
    if(_koma_glslc AND _koma_host_cc AND _koma_host_cxx AND _koma_vulkan_lib)
        set(spirv_tag vulkan-sdk-1.4.363.0)
        set(spirv_sha256 5b3a0d099f5c7649e29c0938476c462e71d66ad89a0bde42fa1ba3eb476956c9)
        koma_fetch_cached(spirv_headers_archive
            "spirv-headers-${spirv_tag}.tar.gz"
            "https://github.com/KhronosGroup/SPIRV-Headers/archive/refs/tags/${spirv_tag}.tar.gz"
            SHA256 "${spirv_sha256}")
        set(SPIRV_HEADERS_ENABLE_TESTS OFF CACHE BOOL "" FORCE)
        set(SPIRV_HEADERS_ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
        FetchContent_Declare(spirv_headers
            URL "${spirv_headers_archive}"
            URL_HASH SHA256=${spirv_sha256}
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
        FetchContent_MakeAvailable(spirv_headers)

        set(vk_cmake_dir "${CMAKE_CURRENT_BINARY_DIR}/vk_cmake_modules")
        file(MAKE_DIRECTORY "${vk_cmake_dir}")
        file(WRITE "${vk_cmake_dir}/SPIRV-HeadersConfig.cmake"
            "if(NOT TARGET SPIRV-Headers::SPIRV-Headers)\n"
            "    add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)\n"
            "    set_target_properties(SPIRV-Headers::SPIRV-Headers PROPERTIES\n"
            "        INTERFACE_INCLUDE_DIRECTORIES \"${spirv_headers_SOURCE_DIR}/include\")\n"
            "endif()\n"
            "set(SPIRV-Headers_FOUND TRUE)\n")
        set(SPIRV-Headers_DIR "${vk_cmake_dir}" CACHE PATH "" FORCE)
        unset(GGML_VULKAN_SPIRV_INCLUDE_DIR CACHE)

        set(_koma_host_c_flags "-O2")
        set(_koma_host_linker_flags "")
        if(_koma_host_is_mingw)
            get_filename_component(_koma_host_bin_dir "${_koma_host_cxx}" DIRECTORY)
            # -B pins w64devkit's own x86_64 as.exe/ld.exe so 32-bit tools on PATH (e.g. FPC) cannot hijack assembly.
            set(_koma_host_c_flags "-O2 -B${_koma_host_bin_dir}")
            set(_koma_host_linker_flags "-static -B${_koma_host_bin_dir}")
        endif()
        file(TO_CMAKE_PATH "${CMAKE_MAKE_PROGRAM}" _koma_make_prog)
        set(_koma_host_toolchain "${CMAKE_CURRENT_BINARY_DIR}/koma-vk-host-toolchain.cmake")
        file(WRITE "${_koma_host_toolchain}"
            "set(CMAKE_BUILD_TYPE Release)\n"
            "set(CMAKE_C_FLAGS \"${_koma_host_c_flags}\")\n"
            "set(CMAKE_CXX_FLAGS \"${_koma_host_c_flags}\")\n"
            "set(CMAKE_EXE_LINKER_FLAGS \"${_koma_host_linker_flags}\")\n"
            "set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)\n"
            "set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY NEVER)\n"
            "set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE NEVER)\n"
            "set(CMAKE_C_COMPILER \"${_koma_host_cc}\")\n"
            "set(CMAKE_CXX_COMPILER \"${_koma_host_cxx}\")\n"
            "set(CMAKE_MAKE_PROGRAM \"${_koma_make_prog}\" CACHE FILEPATH \"\" FORCE)\n")

        set(vk_headers_tag vulkan-sdk-1.4.363.0)
        set(vk_headers_sha256 4a078be12bef21cfebc09d878b77a63cff9d68f899254a0b00d0e37ef73e7f7e)
        koma_fetch_cached(vk_headers_archive
            "vulkan-headers-${vk_headers_tag}.tar.gz"
            "https://github.com/KhronosGroup/Vulkan-Headers/archive/refs/tags/${vk_headers_tag}.tar.gz"
            SHA256 "${vk_headers_sha256}")
        set(vk_hpp_tag v1.4.363)
        set(vk_hpp_sha256 abfff8c031e15463df24ff4fcf987d1e636afd906a2d2a15044b9ebb7edc9ed1)
        koma_fetch_cached(vk_hpp_archive
            "vulkan-hpp-${vk_hpp_tag}.tar.gz"
            "https://github.com/KhronosGroup/Vulkan-Hpp/archive/refs/tags/${vk_hpp_tag}.tar.gz"
            SHA256 "${vk_hpp_sha256}")

        set(vk_include_root "${CMAKE_CURRENT_BINARY_DIR}/vk_include")
        if(NOT EXISTS "${vk_include_root}/vulkan/vulkan.hpp" OR NOT EXISTS "${vk_include_root}/vulkan/vulkan_core.h")
            set(_vk_stage "${CMAKE_CURRENT_BINARY_DIR}/vk_stage")
            file(MAKE_DIRECTORY "${_vk_stage}" "${vk_include_root}/vulkan" "${vk_include_root}/vk_video")
            file(ARCHIVE_EXTRACT INPUT "${vk_headers_archive}" DESTINATION "${_vk_stage}")
            file(ARCHIVE_EXTRACT INPUT "${vk_hpp_archive}" DESTINATION "${_vk_stage}")
            file(GLOB _vh_dir "${_vk_stage}/Vulkan-Headers-*")
            list(GET _vh_dir 0 _vh_dir)
            file(GLOB _vhpp_dir "${_vk_stage}/Vulkan-Hpp-*")
            list(GET _vhpp_dir 0 _vhpp_dir)
            file(COPY "${_vh_dir}/include/vulkan/" DESTINATION "${vk_include_root}/vulkan")
            if(EXISTS "${_vh_dir}/include/vk_video")
                file(COPY "${_vh_dir}/include/vk_video/" DESTINATION "${vk_include_root}/vk_video")
            endif()
            file(COPY "${_vhpp_dir}/vulkan/" DESTINATION "${vk_include_root}/vulkan")
        endif()

        set(Vulkan_INCLUDE_DIR "${vk_include_root}" CACHE PATH "" FORCE)
        set(Vulkan_LIBRARY "${_koma_vulkan_lib}" CACHE FILEPATH "" FORCE)
        set(Vulkan_GLSLC_EXECUTABLE "${_koma_glslc}" CACHE FILEPATH "" FORCE)
        set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${_koma_host_toolchain}" CACHE FILEPATH "" FORCE)
        set(GGML_VULKAN ON CACHE BOOL "" FORCE)
        message(STATUS "Koma Vulkan GPU enabled (glslc=${_koma_glslc}, host=${_koma_host_cxx})")
    else()
        message(STATUS "Vulkan host toolchain or glslc missing; building without optional Vulkan module (glslc=${_koma_glslc}, host=${_koma_host_cxx}, lib=${_koma_vulkan_lib})")
    endif()
endif()

FetchContent_Declare(llama_src
    URL "${llama_archive}"
    URL_HASH SHA256=${llama_sha256}
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
FetchContent_MakeAvailable(llama_src)

include("${CMAKE_CURRENT_SOURCE_DIR}/patch_ggml_vulkan.cmake")
koma_patch_ggml_vulkan("${llama_src_SOURCE_DIR}/ggml/src/ggml-vulkan/ggml-vulkan.cpp")

add_library(koma_llama SHARED bridge.cpp)
target_link_libraries(koma_llama PRIVATE llama ggml android log dl)
target_link_options(koma_llama PRIVATE "-Wl,--exclude-libs,ALL")
