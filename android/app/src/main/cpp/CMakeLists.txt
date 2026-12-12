cmake_minimum_required(VERSION 3.22.1)
project(nonet_recording_file LANGUAGES C)

# C only: no additional STL runtime and no private WebRTC JNI symbols.
add_library(nonet_recording_file SHARED recording_file.c recording_file_jni.c)
set_target_properties(nonet_recording_file PROPERTIES C_STANDARD 11
    C_STANDARD_REQUIRED YES C_EXTENSIONS NO C_VISIBILITY_PRESET hidden)
target_compile_options(nonet_recording_file PRIVATE -Wall -Wextra -Wpedantic -Werror)

if(NOT NONET_WEAR_BUILD)
    add_library(nonet_internet_curve SHARED
        ../../../../../native/private_internet/curve.c)
    set_target_properties(nonet_internet_curve PROPERTIES C_STANDARD 11
        C_STANDARD_REQUIRED YES C_EXTENSIONS NO C_VISIBILITY_PRESET hidden)
endif()
