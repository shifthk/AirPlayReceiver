cmake_minimum_required(VERSION 3.22.1)
project(airplay C CXX)

set(THIRD_PARTY ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party)
set(UXPLAY ${THIRD_PARTY}/UxPlay/lib)
set(PLIST ${THIRD_PARTY}/libplist)

find_package(openssl REQUIRED CONFIG)

# --- libplist (normally built with autotools; these are the values configure would detect on bionic)
add_library(plist STATIC
    ${PLIST}/src/base64.c
    ${PLIST}/src/bytearray.c
    ${PLIST}/src/hashtable.c
    ${PLIST}/src/ptrarray.c
    ${PLIST}/src/time64.c
    ${PLIST}/src/common.c
    ${PLIST}/src/xplist.c
    ${PLIST}/src/bplist.c
    ${PLIST}/src/jsmn.c
    ${PLIST}/src/jplist.c
    ${PLIST}/src/oplist.c
    ${PLIST}/src/out-default.c
    ${PLIST}/src/out-plutil.c
    ${PLIST}/src/out-limd.c
    ${PLIST}/src/plist.c
    ${PLIST}/libcnary/node.c
    ${PLIST}/libcnary/node_list.c)
target_include_directories(plist
    PUBLIC ${PLIST}/include
    PRIVATE ${PLIST}/src ${PLIST} ${PLIST}/libcnary/include)
target_compile_definitions(plist PRIVATE
    PACKAGE_VERSION="2.7.0"
    HAVE_STRDUP HAVE_STRNDUP HAVE_STRERROR HAVE_GMTIME_R HAVE_LOCALTIME_R
    HAVE_TIMEGM HAVE_STRPTIME HAVE_MEMMEM HAVE_TM_TM_GMTOFF HAVE_TM_TM_ZONE
    __LITTLE_ENDIAN__=1)
target_compile_options(plist PRIVATE -w)

# --- UxPlay protocol library (lib/), minus its mDNS backends
file(GLOB UXPLAY_SOURCES ${UXPLAY}/*.c)
file(GLOB PLAYFAIR_SOURCES ${UXPLAY}/playfair/*.c)
file(GLOB FAIRPLAY_V2_SOURCES ${UXPLAY}/fairplay_v2/*.c)
file(GLOB LLHTTP_SOURCES ${UXPLAY}/llhttp/*.c)

add_library(uxplay STATIC
    ${UXPLAY_SOURCES}
    ${PLAYFAIR_SOURCES}
    ${FAIRPLAY_V2_SOURCES}
    ${LLHTTP_SOURCES}
    android_dnssd.c)
target_include_directories(uxplay PUBLIC
    ${UXPLAY} ${UXPLAY}/playfair ${UXPLAY}/fairplay_v2 ${UXPLAY}/llhttp)
target_compile_definitions(uxplay PUBLIC
    STANDALONE __STDC_CONSTANT_MACROS __STDC_LIMIT_MACROS TARGET_POSIX _LINUX _REENTRANT
    NOHOLD PLIST_210 PLIST_230 OPENSSL_API_COMPAT=0x10101000L)
target_compile_options(uxplay PRIVATE -O2 -w)
target_link_libraries(uxplay PUBLIC plist openssl::crypto)

# --- JNI glue: callbacks, MediaCodec video/audio, AAudio output
add_library(airplay SHARED airplay_jni.cpp)
target_compile_features(airplay PRIVATE cxx_std_17)
target_link_libraries(airplay uxplay mediandk aaudio android log)
