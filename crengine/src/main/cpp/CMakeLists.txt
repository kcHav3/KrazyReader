cmake_minimum_required(VERSION 3.22)
project(krazy_crengine LANGUAGES C CXX)

include(ExternalProject)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

set(KRAZY_PNG_DEBUG_SUFFIX "")
set(KRAZY_FREETYPE_DEBUG_SUFFIX "")
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    set(KRAZY_PNG_DEBUG_SUFFIX "d")
    set(KRAZY_FREETYPE_DEBUG_SUFFIX "d")
endif()

if(NOT DEFINED ANDROID_ABI)
    set(ANDROID_ABI arm64-v8a)
endif()
if(NOT DEFINED ANDROID_PLATFORM)
    set(ANDROID_PLATFORM android-24)
endif()

if(NOT DEFINED KRAZY_NDK_ROOT OR KRAZY_NDK_ROOT STREQUAL "" OR
   NOT EXISTS "${KRAZY_NDK_ROOT}")
    if(DEFINED CMAKE_ANDROID_NDK)
        set(KRAZY_NDK_ROOT "${CMAKE_ANDROID_NDK}")
    elseif(DEFINED ANDROID_NDK)
        set(KRAZY_NDK_ROOT "${ANDROID_NDK}")
    elseif(DEFINED CMAKE_TOOLCHAIN_FILE)
        get_filename_component(_krazy_ndk_root "${CMAKE_TOOLCHAIN_FILE}" DIRECTORY)
        get_filename_component(_krazy_ndk_root "${_krazy_ndk_root}/../.." ABSOLUTE)
        set(KRAZY_NDK_ROOT "${_krazy_ndk_root}")
    else()
        message(FATAL_ERROR "Could not determine Android NDK root")
    endif()
endif()
set(KRAZY_NDK_ROOT "${KRAZY_NDK_ROOT}" CACHE PATH "Android NDK root" FORCE)
set(THIRD_PARTY_SRC "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(THIRD_PARTY_PREFIX "${CMAKE_BINARY_DIR}/third_party-prefix")
set(CRENGINE_PREFIX "${CMAKE_BINARY_DIR}/crengine-prefix")

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(KRAZY_AUTOTOOLS_HOST "aarch64-linux-android")
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(KRAZY_AUTOTOOLS_HOST "arm-linux-androideabi")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(KRAZY_AUTOTOOLS_HOST "x86_64-linux-android")
elseif(ANDROID_ABI STREQUAL "x86")
    set(KRAZY_AUTOTOOLS_HOST "i686-linux-android")
else()
    message(FATAL_ERROR "Unsupported ANDROID_ABI=${ANDROID_ABI}")
endif()
if(ANDROID_PLATFORM MATCHES "^android-([0-9]+)$")
    set(KRAZY_ANDROID_API "${CMAKE_MATCH_1}")
else()
    set(KRAZY_ANDROID_API "${CMAKE_SYSTEM_VERSION}")
endif()

set(KRAZY_MAKE_PROGRAM "${KRAZY_NDK_ROOT}/prebuilt/linux-x86_64/bin/make")
if(NOT EXISTS "${KRAZY_MAKE_PROGRAM}")
    message(FATAL_ERROR "NDK make not found at ${KRAZY_MAKE_PROGRAM}")
endif()
set(KRAZY_TOOLCHAIN_BIN "${KRAZY_NDK_ROOT}/toolchains/llvm/prebuilt/linux-x86_64/bin")
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(KRAZY_AUTOTOOLS_CC "${KRAZY_TOOLCHAIN_BIN}/aarch64-linux-android${KRAZY_ANDROID_API}-clang")
    set(KRAZY_AUTOTOOLS_CXX "${KRAZY_TOOLCHAIN_BIN}/aarch64-linux-android${KRAZY_ANDROID_API}-clang++")
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(KRAZY_AUTOTOOLS_CC "${KRAZY_TOOLCHAIN_BIN}/armv7a-linux-androideabi${KRAZY_ANDROID_API}-clang")
    set(KRAZY_AUTOTOOLS_CXX "${KRAZY_TOOLCHAIN_BIN}/armv7a-linux-androideabi${KRAZY_ANDROID_API}-clang++")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(KRAZY_AUTOTOOLS_CC "${KRAZY_TOOLCHAIN_BIN}/x86_64-linux-android${KRAZY_ANDROID_API}-clang")
    set(KRAZY_AUTOTOOLS_CXX "${KRAZY_TOOLCHAIN_BIN}/x86_64-linux-android${KRAZY_ANDROID_API}-clang++")
elseif(ANDROID_ABI STREQUAL "x86")
    set(KRAZY_AUTOTOOLS_CC "${KRAZY_TOOLCHAIN_BIN}/i686-linux-android${KRAZY_ANDROID_API}-clang")
    set(KRAZY_AUTOTOOLS_CXX "${KRAZY_TOOLCHAIN_BIN}/i686-linux-android${KRAZY_ANDROID_API}-clang++")
endif()
foreach(krazy_autotools_compiler IN LISTS KRAZY_AUTOTOOLS_CC KRAZY_AUTOTOOLS_CXX)
    if(NOT EXISTS "${krazy_autotools_compiler}")
        message(FATAL_ERROR "NDK autotools compiler not found at ${krazy_autotools_compiler}")
    endif()
endforeach()

set(KRAZY_TOOLCHAIN_ARGS
    -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}
    -DANDROID_ABI=${ANDROID_ABI}
    -DANDROID_PLATFORM=${ANDROID_PLATFORM}
    -DANDROID_STL=c++_static
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
    -DCMAKE_BUILD_TYPE=${CMAKE_BUILD_TYPE}
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON
    -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}
)

function(krazy_add_cmake_external name source_dir prefix)
    cmake_parse_arguments(EXT "" "" "DEPENDS;ARGS;BYPRODUCTS;FIND_ROOT" ${ARGN})
    set(binary_dir "${CMAKE_BINARY_DIR}/external/${name}")
    set(byproducts "")
    if(name STREQUAL "zlib")
        set(byproducts "${prefix}/lib/libz.a")
    elseif(name STREQUAL "libpng")
        set(byproducts "${prefix}/lib/libpng16${KRAZY_PNG_DEBUG_SUFFIX}.a")
    elseif(name STREQUAL "libjpeg_turbo")
        set(byproducts "${prefix}/lib/libjpeg.a" "${prefix}/lib/libturbojpeg.a")
    elseif(name STREQUAL "libwebp")
        set(byproducts "${prefix}/lib/libwebp.a" "${prefix}/lib/libwebpdemux.a")
    elseif(name STREQUAL "freetype")
        set(byproducts "${prefix}/lib/libfreetype${KRAZY_FREETYPE_DEBUG_SUFFIX}.a")
    elseif(name STREQUAL "harfbuzz")
        set(byproducts "${prefix}/lib/libharfbuzz.a")
    elseif(name STREQUAL "utf8proc")
        set(byproducts "${prefix}/lib/libutf8proc.a")
    elseif(name STREQUAL "zstd")
        set(byproducts "${prefix}/lib/libzstd.a")
    elseif(name STREQUAL "crengine_ng")
        set(byproducts "${prefix}/lib/libcrengine-ng.a")
    endif()
    set(find_root "${prefix}")
    if(EXT_FIND_ROOT)
        set(find_root "${EXT_FIND_ROOT}")
    endif()
    set(depends "")
    if(EXT_DEPENDS)
        set(depends DEPENDS ${EXT_DEPENDS})
    endif()
    ExternalProject_Add(${name}
        SOURCE_DIR "${source_dir}"
        BINARY_DIR "${binary_dir}"
        INSTALL_DIR "${prefix}"
        CMAKE_GENERATOR "${CMAKE_GENERATOR}"
        CMAKE_ARGS
            ${KRAZY_TOOLCHAIN_ARGS}
            -DCMAKE_INSTALL_PREFIX=${prefix}
            -DCMAKE_FIND_ROOT_PATH=${find_root}
            -DCMAKE_PREFIX_PATH=${find_root}
            ${EXT_ARGS}
        BUILD_COMMAND ${CMAKE_COMMAND} --build "${binary_dir}" --parallel 2
        INSTALL_COMMAND ${CMAKE_COMMAND} --install "${binary_dir}"
        BUILD_BYPRODUCTS ${byproducts}
        UPDATE_COMMAND ""
        ${depends}
    )
endfunction()

function(krazy_add_autotools_external name source_dir lib_name)
    set(prefix "${THIRD_PARTY_PREFIX}")
    set(binary_dir "${CMAKE_BINARY_DIR}/external/${name}")
    set(cflags "-O2 -fPIC")
    set(make_path "${KRAZY_NDK_ROOT}/prebuilt/linux-x86_64/bin")
    foreach(generated_file aclocal.m4 Makefile.in configure config.h.in)
        if(EXISTS "${source_dir}/${generated_file}")
            file(TOUCH "${source_dir}/${generated_file}")
        endif()
    endforeach()
    set(build_command
        ${CMAKE_COMMAND} -E env PATH=${make_path}:$ENV{PATH}
        ${KRAZY_MAKE_PROGRAM} -j2
    )
    set(install_command
        ${CMAKE_COMMAND} -E env PATH=${make_path}:$ENV{PATH}
        ${KRAZY_MAKE_PROGRAM} install
    )
    if(name STREQUAL "fribidi")
        set(build_command
            ${CMAKE_COMMAND} -E env PATH=${make_path}:$ENV{PATH}
            ${KRAZY_MAKE_PROGRAM} -C lib -j2
        )
        set(install_command
            ${CMAKE_COMMAND} -E env PATH=${make_path}:$ENV{PATH}
            ${KRAZY_MAKE_PROGRAM} -C lib install
        )
    endif()
    ExternalProject_Add(${name}
        SOURCE_DIR "${source_dir}"
        BINARY_DIR "${binary_dir}"
        CONFIGURE_COMMAND
            ${CMAKE_COMMAND} -E env
                CC=${KRAZY_AUTOTOOLS_CC}
                CXX=${KRAZY_AUTOTOOLS_CXX}
                AR=${CMAKE_AR}
                RANLIB=${CMAKE_RANLIB}
                CFLAGS=${cflags}
                CXXFLAGS=${cflags}
                "${source_dir}/configure"
                --host=${KRAZY_AUTOTOOLS_HOST}
                --prefix=${prefix}
                --enable-static
                --disable-shared
                --disable-dependency-tracking
        BUILD_COMMAND ${build_command}
        INSTALL_COMMAND ${install_command}
        BUILD_BYPRODUCTS "${prefix}/lib/${lib_name}"
        UPDATE_COMMAND ""
    )
endfunction()

krazy_add_cmake_external(zlib "${THIRD_PARTY_SRC}/zlib-1.3.2" "${THIRD_PARTY_PREFIX}"
    ARGS -DZLIB_BUILD_EXAMPLES=OFF
)

krazy_add_cmake_external(libpng "${THIRD_PARTY_SRC}/libpng-1.6.58" "${THIRD_PARTY_PREFIX}"
    DEPENDS zlib
    ARGS
        -DPNG_SHARED=OFF
        -DPNG_STATIC=ON
        -DPNG_FRAMEWORK=OFF
        -DPNG_TESTS=OFF
        -DPNG_TOOLS=OFF
        -DPNG_DEBUG=OFF
        -DPNG_DEBUG_POSTFIX=${KRAZY_PNG_DEBUG_SUFFIX}
        -DZLIB_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libz.a
        -DZLIB_INCLUDE_DIR=${THIRD_PARTY_PREFIX}/include
)

krazy_add_cmake_external(libjpeg_turbo "${THIRD_PARTY_SRC}/libjpeg-turbo-3.1.4.1" "${THIRD_PARTY_PREFIX}"
    ARGS
        -DENABLE_SHARED=OFF
        -DENABLE_STATIC=ON
        -DWITH_TOOLS=OFF
        -DWITH_JAVA=OFF
        -DWITH_SIMD=ON
        -DWITH_JPEG7=ON
        -DWITH_JPEG8=ON
        -DWITH_TURBOJPEG=ON
)

krazy_add_cmake_external(libwebp "${THIRD_PARTY_SRC}/libwebp-1.6.0" "${THIRD_PARTY_PREFIX}"
    ARGS
        -DBUILD_SHARED_LIBS=OFF
        -DWEBP_ENABLE_SIMD=ON
        -DWEBP_BUILD_ANIM_UTILS=OFF
        -DWEBP_BUILD_CWEBP=OFF
        -DWEBP_BUILD_DWEBP=OFF
        -DWEBP_BUILD_GIF2WEBP=OFF
        -DWEBP_BUILD_IMG2WEBP=OFF
        -DWEBP_BUILD_WEBPINFO=OFF
        -DWEBP_BUILD_WEBPMUX=OFF
        -DWEBP_BUILD_VWEBP=OFF
        -DWEBP_BUILD_EXTRAS=OFF
        -DWEBP_USE_THREAD=ON
        -DWEBP_BUILD_WEBP_JS=OFF
)

krazy_add_cmake_external(freetype "${THIRD_PARTY_SRC}/freetype-2.14.3" "${THIRD_PARTY_PREFIX}"
    DEPENDS zlib libpng
    ARGS
        -DBUILD_SHARED_LIBS=OFF
        -DFT_REQUIRE_ZLIB=ON
        -DFT_DISABLE_BZIP2=ON
        -DFT_REQUIRE_PNG=ON
        -DFT_DISABLE_HARFBUZZ=ON
        -DFT_DISABLE_BROTLI=ON
        -DZLIB_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libz.a
        -DZLIB_INCLUDE_DIR=${THIRD_PARTY_PREFIX}/include
        -DPNG_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libpng16${KRAZY_PNG_DEBUG_SUFFIX}.a
        -DPNG_PNG_INCLUDE_DIR=${THIRD_PARTY_PREFIX}/include
)

krazy_add_cmake_external(harfbuzz "${THIRD_PARTY_SRC}/harfbuzz-14.3.1" "${THIRD_PARTY_PREFIX}"
    DEPENDS freetype zlib
    ARGS
        -DBUILD_SHARED_LIBS=OFF
        -DHB_HAVE_FREETYPE=ON
        -DHB_HAVE_GRAPHITE2=OFF
        -DHB_HAVE_GLIB=OFF
        -DHB_HAVE_GOBJECT=OFF
        -DHB_HAVE_ICU=OFF
        -DHB_HAVE_UNISCRIBE=OFF
        -DHB_BUILD_UTILS=OFF
        -DHB_BUILD_SUBSET=OFF
        -DFREETYPE_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libfreetype${KRAZY_FREETYPE_DEBUG_SUFFIX}.a
        -DFREETYPE_INCLUDE_DIRS=${THIRD_PARTY_PREFIX}/include/freetype2
)

krazy_add_autotools_external(fribidi "${THIRD_PARTY_SRC}/fribidi-1.0.16" "libfribidi.a")
krazy_add_autotools_external(libunibreak "${THIRD_PARTY_SRC}/libunibreak-7.0" "libunibreak.a")

krazy_add_cmake_external(utf8proc "${THIRD_PARTY_SRC}/utf8proc-2.11.3" "${THIRD_PARTY_PREFIX}"
    ARGS
        -DBUILD_SHARED_LIBS=OFF
        -DUTF8PROC_INSTALL=ON
        -DUTF8PROC_ENABLE_TESTING=OFF
)

krazy_add_cmake_external(zstd "${THIRD_PARTY_SRC}/zstd-1.5.7/build/cmake" "${THIRD_PARTY_PREFIX}"
    ARGS
        -DZSTD_BUILD_SHARED=OFF
        -DZSTD_BUILD_STATIC=ON
        -DZSTD_LEGACY_SUPPORT=OFF
        -DZSTD_MULTITHREAD_SUPPORT=OFF
        -DZSTD_BUILD_PROGRAMS=OFF
        -DZSTD_BUILD_CONTRIB=OFF
)

krazy_add_cmake_external(crengine_ng "${THIRD_PARTY_SRC}/crengine-ng-0.9.15" "${CRENGINE_PREFIX}"
    DEPENDS zlib libpng libjpeg_turbo libwebp freetype harfbuzz fribidi libunibreak utf8proc zstd
    FIND_ROOT ${THIRD_PARTY_PREFIX}
    ARGS
        -DZLIB_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libz.a
        -DZLIB_INCLUDE_DIR=${THIRD_PARTY_PREFIX}/include
        -DPNG_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libpng16${KRAZY_PNG_DEBUG_SUFFIX}.a
        -DPNG_PNG_INCLUDE_DIR=${THIRD_PARTY_PREFIX}/include
        -DJPEG_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libjpeg.a
        -DJPEG_INCLUDE_DIR=${THIRD_PARTY_PREFIX}/include
        -DFREETYPE_LIBRARY=${THIRD_PARTY_PREFIX}/lib/libfreetype${KRAZY_FREETYPE_DEBUG_SUFFIX}.a
        -DFREETYPE_INCLUDE_DIRS=${THIRD_PARTY_PREFIX}/include/freetype2
        -DFREETYPE_INCLUDE_DIR_freetype2=${THIRD_PARTY_PREFIX}/include/freetype2
        -DFREETYPE_INCLUDE_DIR_ft2build=${THIRD_PARTY_PREFIX}/include/freetype2
        -DWebP_DIR=${THIRD_PARTY_PREFIX}/lib/cmake/WebP
        -Dzstd_DIR=${THIRD_PARTY_PREFIX}/lib/cmake/zstd
        -Dutf8proc_DIR=${THIRD_PARTY_PREFIX}/lib/cmake/utf8proc
        -DBUILD_SHARED_LIBS=OFF
        -DADD_DEBUG_EXTRA_OPTS=OFF
        -DDOC_DATA_COMPRESSION_LEVEL=3
        -DDOC_BUFFER_SIZE=0x1000000
        -DENABLE_LARGEFILE_SUPPORT=ON
        -DUSE_COLOR_BACKBUFFER=ON
        -DUSE_LOCALE_DATA=ON
        -DLDOM_USE_OWN_MEM_MAN=OFF
        -DWITH_LIBPNG=ON
        -DWITH_LIBJPEG=ON
        -DWITH_LIBWEBP=ON
        -DWITH_LIBJXL=OFF
        -DWITH_FREETYPE=ON
        -DWITH_HARFBUZZ=ON
        -DWITH_LIBUNIBREAK=ON
        -DWITH_FRIBIDI=ON
        -DWITH_ZSTD=ON
        -DWITH_UTF8PROC=ON
        -DWITH_FONTCONFIG=OFF
        -Dzstd_USE_STATIC_LIBS=ON
        -DFriBidi_USE_STATIC_LIBS=ON
        -Dharfbuzz_USE_STATIC_LIBS=ON
        -DJXL_USE_STATIC_LIBS=ON
        -Dlibunibreak_USE_STATIC_LIBS=ON
        -Dutf8proc_USE_STATIC_LIBS=ON
        -DWebP_USE_STATIC_LIBS=ON
        -DUSE_GIF=ON
        -DUSE_NANOSVG=ON
        -DUSE_CHM=ON
        -DUSE_ANTIWORD=ON
        -DUSE_SHASUM=ON
        -DUSE_CMARK_GFM=OFF
        -DUSE_MD4C=ON
        -DBUILD_TOOLS=OFF
        -DENABLE_UNITTESTING=OFF
        -DENABLE_LTO=OFF
)

add_library(krazycrengine SHARED
    jni/krazy_crengine_jni.cpp
    jni/jnigraphicslib.cpp
    jni/lvcolordrawbufex.cpp
)
add_dependencies(krazycrengine crengine_ng)

set_target_properties(krazycrengine PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)

target_compile_definitions(krazycrengine PRIVATE
    LINUX=1
    _LINUX=1
    LVLONG_FILE_SUPPORT=1
    CR_EMULATE_GETTEXT=1
)

target_include_directories(krazycrengine PRIVATE
    "${CRENGINE_PREFIX}/include/crengine-ng"
)

target_compile_options(krazycrengine PRIVATE
    -fvisibility=hidden
    -fexceptions
    -frtti
)

target_link_libraries(krazycrengine PRIVATE
    "-Wl,--start-group"
    "${CRENGINE_PREFIX}/lib/libcrengine-ng.a"
    "${THIRD_PARTY_PREFIX}/lib/libharfbuzz.a"
    "${THIRD_PARTY_PREFIX}/lib/libfreetype${KRAZY_FREETYPE_DEBUG_SUFFIX}.a"
    "${THIRD_PARTY_PREFIX}/lib/libpng16${KRAZY_PNG_DEBUG_SUFFIX}.a"
    "${THIRD_PARTY_PREFIX}/lib/libjpeg.a"
    "${THIRD_PARTY_PREFIX}/lib/libwebpdemux.a"
    "${THIRD_PARTY_PREFIX}/lib/libwebp.a"
    "${THIRD_PARTY_PREFIX}/lib/libfribidi.a"
    "${THIRD_PARTY_PREFIX}/lib/libunibreak.a"
    "${THIRD_PARTY_PREFIX}/lib/libutf8proc.a"
    "${THIRD_PARTY_PREFIX}/lib/libzstd.a"
    "${THIRD_PARTY_PREFIX}/lib/libz.a"
    "-Wl,--end-group"
    android
    log
    m
    dl
)

target_link_options(krazycrengine PRIVATE
    "$<$<CONFIG:Release>:-Wl,-s>"
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
    "-Wl,--exclude-libs,ALL"
)
