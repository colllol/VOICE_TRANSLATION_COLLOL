cmake_minimum_required(VERSION 3.22.1)
project(livevoice_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Đường dẫn tới whisper.cpp đã vendor. Cho phép override bằng -DWHISPER_CPP_DIR=...
if(NOT DEFINED WHISPER_CPP_DIR)
    get_filename_component(WHISPER_CPP_DIR
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../third_party/whisper.cpp" ABSOLUTE)
endif()

if(NOT EXISTS "${WHISPER_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR
        "Không tìm thấy whisper.cpp tại ${WHISPER_CPP_DIR}. "
        "Chạy scripts/fetch_whisper_cpp.sh trước khi build.")
endif()

# Chỉ build thư viện whisper, không build example/test/server.
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_IS_DEV   OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS   OFF CACHE BOOL "" FORCE)
set(WHISPER_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)

# GGML: build tĩnh, không OpenMP (NDK không có), không native-tune (cross-compile),
# không tải thêm phụ thuộc mạng lúc build.
set(BUILD_SHARED_LIBS  OFF CACHE BOOL "" FORCE)
set(GGML_STATIC        ON  CACHE BOOL "" FORCE)
set(GGML_NATIVE        OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP        OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE        OFF CACHE BOOL "" FORCE)
set(GGML_ALL_WARNINGS  OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL    OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI  OFF CACHE BOOL "" FORCE)

add_subdirectory("${WHISPER_CPP_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/whisper.cpp" EXCLUDE_FROM_ALL)

add_library(whisperjni SHARED whisper_jni.cpp)

target_include_directories(whisperjni PRIVATE "${WHISPER_CPP_DIR}/include")

target_link_libraries(whisperjni
    whisper
    android
    log
)

target_compile_options(whisperjni PRIVATE -fvisibility=hidden -fexceptions)
target_link_options(whisperjni PRIVATE -Wl,--gc-sections)