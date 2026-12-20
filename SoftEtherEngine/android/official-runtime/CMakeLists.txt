cmake_minimum_required(VERSION 3.20)

project(VpnMSoftEtherOfficialRuntime C)

if(NOT ANDROID OR NOT CMAKE_SYSTEM_NAME STREQUAL "Android")
  message(FATAL_ERROR "This target must be configured with the Android NDK toolchain.")
endif()

if(NOT DEFINED SE_UPSTREAM_ROOT OR NOT EXISTS "${SE_UPSTREAM_ROOT}/src/Cedar/CMakeLists.txt")
  message(FATAL_ERROR "Set SE_UPSTREAM_ROOT to the pinned SoftEtherVPN source checkout.")
endif()

get_filename_component(SE_REPO_ROOT "${SE_UPSTREAM_ROOT}" ABSOLUTE)
set(CMAKE_C_STANDARD 99)

if(NOT DEFINED VCPKG_TARGET_TRIPLET)
  message(FATAL_ERROR "The official Android runtime requires a pinned vcpkg Android triplet.")
endif()

find_package(OpenSSL CONFIG REQUIRED)
find_package(unofficial-sodium CONFIG REQUIRED)
find_package(ZLIB REQUIRED)

set(OQS_ENABLE OFF CACHE BOOL "Disable optional OQS provider in the Android POC" FORCE)
set(SKIP_CPU_FEATURES ON CACHE BOOL "Use the portable Android CPU path" FORCE)

add_definitions(-DUNIX -DOS_UNIX -DUNIX_LINUX -DUNIX_ANDROID)
add_definitions(-D_REENTRANT -DREENTRANT -D_THREAD_SAFE -D_THREADSAFE -DTHREAD_SAFE -DTHREADSAFE -D_FILE_OFFSET_BITS=64)
add_definitions(-DSKIP_CPU_FEATURES -DSKIP_OQS_PROVIDER)

# Observation-only staged cleanup diagnostics. Disabled in normal builds;
# enable explicitly for a diagnostic APK (no teardown/JNI behavior changes).
option(VPNM_NATIVE_CLEANUP_DIAGNOSTICS "Enable staged native cleanup diagnostics" OFF)
if(VPNM_NATIVE_CLEANUP_DIAGNOSTICS)
  add_compile_definitions(VPNM_NATIVE_CLEANUP_DIAGNOSTICS=1)
  message(STATUS "VpnM native cleanup diagnostics: ENABLED")
endif()
if(CMAKE_SIZEOF_VOID_P EQUAL 8)
  add_definitions(-DCPU_64)
endif()
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
  add_definitions(-D_DEBUG -DDEBUG)
else()
  add_definitions(-DNDEBUG -DVPN_SPEED)
endif()

add_subdirectory("${SE_REPO_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/softether-core")

# The VpnM Android diagnostics patches in Cedar call __android_log_print; the
# upstream Cedar target only links Mayaqua, so link the NDK log library here.
if(TARGET cedar)
  target_link_libraries(cedar PRIVATE log)
endif()

set(SE_ANDROID_CPP "${SE_REPO_ROOT}/SoftEtherVPN-Android/app/src/main/cpp")
foreach(required_file
    "${SE_ANDROID_CPP}/se_jni.c"
    "${SE_ANDROID_CPP}/se_cfg.c"
    "${SE_ANDROID_CPP}/se_cfg.h"
    "${SE_ANDROID_CPP}/vpnm_socket_protector_jni.c"
    "${SE_ANDROID_CPP}/vpnm_dns_resolver_jni.c")
  if(NOT EXISTS "${required_file}")
    message(FATAL_ERROR "Required official/VpnM JNI source is missing: ${required_file}")
  endif()
endforeach()

add_library(vpnm_softether_official SHARED
  "${SE_ANDROID_CPP}/se_jni.c"
  "${SE_ANDROID_CPP}/se_cfg.c"
  "${SE_ANDROID_CPP}/vpnm_socket_protector_jni.c"
  "${SE_ANDROID_CPP}/vpnm_dns_resolver_jni.c")

target_include_directories(vpnm_softether_official PRIVATE
  "${SE_REPO_ROOT}/src"
  "${SE_REPO_ROOT}/src/Cedar"
  "${SE_REPO_ROOT}/src/libhamcore/include"
  "${SE_ANDROID_CPP}")

target_link_libraries(vpnm_softether_official PRIVATE cedar mayaqua log m)

if(CMAKE_BUILD_TYPE STREQUAL "Debug")
  target_compile_definitions(vpnm_softether_official PRIVATE SE_DEBUG_LOG)
endif()

set_target_properties(vpnm_softether_official PROPERTIES
  OUTPUT_NAME "vpnm_softether_official"
  C_VISIBILITY_PRESET default
  VISIBILITY_INLINES_HIDDEN OFF)

message(STATUS "VpnM official SoftEther JNI target: vpnm_softether_official")
message(STATUS "Pinned upstream root: ${SE_REPO_ROOT}")
