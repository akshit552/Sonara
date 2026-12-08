cmake_minimum_required(VERSION 3.16)

if(POLICY CMP0091)
    cmake_policy(SET CMP0091 NEW)
endif()

project(sonara_automix LANGUAGES CXX)

set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")

foreach(suffix "" _DEBUG _RELEASE _RELWITHDEBINFO _MINSIZEREL)
    set(CMAKE_LIBRARY_OUTPUT_DIRECTORY${suffix} ${CMAKE_BINARY_DIR})
    set(CMAKE_RUNTIME_OUTPUT_DIRECTORY${suffix} ${CMAKE_BINARY_DIR})
endforeach()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_library(sonara_analysis SHARED
    ${CMAKE_CURRENT_SOURCE_DIR}/loopmix/loop_mix_renderer.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/jni/loopmix_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/jni/pcm_pack_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/analyzer/audio_analysis.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/analyzer/tempo_analysis.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/analyzer/resampler.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/analyzer/mel_spectrogram.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/analyzer/vocal_spectrogram.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/jni/analysis_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/jni/mel_jni.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/jni/vocal_jni.cpp
)

target_include_directories(sonara_analysis PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party
)

if(DEFINED ENV{JAVA_HOME})
    target_include_directories(sonara_analysis PRIVATE
        $ENV{JAVA_HOME}/include
        $ENV{JAVA_HOME}/include/linux
        $ENV{JAVA_HOME}/include/win32
        $ENV{JAVA_HOME}/include/darwin
    )
else()
    find_package(JNI REQUIRED)
    target_include_directories(sonara_analysis PRIVATE ${JNI_INCLUDE_DIRS})
endif()

if(MSVC)
    target_compile_options(sonara_analysis PRIVATE /O2)
else()
    target_compile_options(sonara_analysis PRIVATE -O2)
endif()

if(WIN32)
    set_target_properties(sonara_analysis PROPERTIES PREFIX "")
endif()

if(MINGW)
    target_link_options(sonara_analysis PRIVATE -static -static-libgcc -static-libstdc++)
endif()

if(WIN32)
    add_library(sonara_wasapi SHARED
        ${CMAKE_CURRENT_SOURCE_DIR}/jni/window_jni.cpp
    )
    set_target_properties(sonara_wasapi PROPERTIES PREFIX "")
    if(DEFINED ENV{JAVA_HOME})
        target_include_directories(sonara_wasapi PRIVATE
            $ENV{JAVA_HOME}/include
            $ENV{JAVA_HOME}/include/win32
        )
    else()
        find_package(JNI REQUIRED)
        target_include_directories(sonara_wasapi PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
    target_link_libraries(sonara_wasapi PRIVATE user32 ole32 uuid dwmapi)
    if(MINGW)
        target_link_options(sonara_wasapi PRIVATE -static -static-libgcc -static-libstdc++)
    endif()
endif()
