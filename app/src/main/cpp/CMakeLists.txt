cmake_minimum_required(VERSION 3.22.1)
project("camera2-mgc-eis")

# The only native engine retained is the MGC EIS+ video stabilizer.
# Photo RAW, multi-frame HDR, denoise, demosaic, colour science and export
# native libraries have been removed from this target and from this source tree.
add_library(my-native-lib SHARED
    mgc_eis_reconstruction_jni.cpp
    mgc_eis_reconstruction/mgc_eis_reconstruction.cpp
    mgc_eis_reconstruction/mgc_type18_engine.cpp
    mgc_eis_reconstruction/mgc_type18_gyro.cpp
    mgc_eis_reconstruction/mgc_type18_lookahead.cpp
    mgc_eis_reconstruction/mgc_type18_projection.cpp
)

target_include_directories(my-native-lib PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/mgc_eis_reconstruction
)

target_compile_features(my-native-lib PRIVATE cxx_std_17)
target_compile_options(my-native-lib PRIVATE
    -O3
    -fno-fast-math
    -ffp-contract=off
    -Wall
    -Wextra
)

find_library(android-log log)
target_link_libraries(my-native-lib PRIVATE ${android-log})
