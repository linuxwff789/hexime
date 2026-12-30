# SPDX-License-Identifier: GPL-3.0-or-later

find_package(Opencc REQUIRED)

add_library(hexime_rime SHARED rime_jni.cpp)
target_link_libraries(hexime_rime rime-static ${Opencc_LIBRARY} log)
target_include_directories(hexime_rime PRIVATE
  "${CMAKE_BINARY_DIR}/librime/src"
  "${CMAKE_SOURCE_DIR}/librime/src"
  "${CMAKE_SOURCE_DIR}/librime/include"
  "${Opencc_INCLUDE_PATH}"
)
target_compile_options(hexime_rime PRIVATE "-ffile-prefix-map=${CMAKE_SOURCE_DIR}=.")

if(HEXIME_LUA_OBJS)
  target_compile_definitions(hexime_rime PRIVATE HEXIME_FORCE_LINK_PLUGINS)
  target_include_directories(hexime_rime PRIVATE
    "${CMAKE_SOURCE_DIR}/librime-lua/src"
    "${CMAKE_SOURCE_DIR}/librime-lua/src/lib"
  )
  if(NOT HEXIME_LUA_MERGED)
    target_sources(hexime_rime PRIVATE ${HEXIME_LUA_OBJS})
  endif()
endif()

# ---- tinyasr（本地离线语音识别，Rust 静态库）----
# CI 里 scripts/build-tinyasr.sh 交叉编译 Rust 后放到 prebuilt/<abi>/libtinyasr.a。
set(HEXIME_TINYASR_LIB "${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libtinyasr.a")
if(NOT EXISTS "${HEXIME_TINYASR_LIB}")
  message(FATAL_ERROR "缺少 tinyasr 预编译静态库: ${HEXIME_TINYASR_LIB}（先运行 scripts/build-tinyasr.sh）")
endif()
add_library(hexime_tinyasr SHARED tinyasr_jni.cpp)
target_include_directories(hexime_tinyasr PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/tinyasr")
target_link_libraries(hexime_tinyasr ${HEXIME_TINYASR_LIB} log m dl)
target_compile_options(hexime_tinyasr PRIVATE "-ffile-prefix-map=${CMAKE_SOURCE_DIR}=.")
