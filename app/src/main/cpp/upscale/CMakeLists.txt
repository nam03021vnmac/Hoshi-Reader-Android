# The shaders are compiled with the NDK's glslc and embedded, so nothing compiles GLSL on the device.
find_program(HOSHI_GLSLC glslc
    PATHS "${ANDROID_NDK}/shader-tools/${ANDROID_HOST_TAG}"
    REQUIRED NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH
)
set(hoshi_upscale_shaders)
foreach(shader convolution output)
    set(source "${CMAKE_CURRENT_SOURCE_DIR}/${shader}.comp")
    set(header "${CMAKE_CURRENT_BINARY_DIR}/${shader}.spv.inc")
    add_custom_command(
        OUTPUT "${header}"
        COMMAND "${HOSHI_GLSLC}" --target-env=vulkan1.1 -O -Werror -mfmt=num -o "${header}" "${source}"
        DEPENDS "${source}"
        VERBATIM
    )
    list(APPEND hoshi_upscale_shaders "${header}")
endforeach()

add_library(hoshiupscale_jni SHARED jni.cpp engine.cpp ${hoshi_upscale_shaders})
target_include_directories(hoshiupscale_jni PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_options(hoshiupscale_jni PRIVATE -fvisibility=hidden -Wall -Wextra -Werror)
target_link_options(hoshiupscale_jni PRIVATE
    -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,-z,max-page-size=16384 -Wl,--no-undefined
)
target_link_libraries(hoshiupscale_jni PRIVATE vulkan)
