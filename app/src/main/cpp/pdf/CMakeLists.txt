add_library(hoshipdf_jni SHARED jni.cpp)
target_compile_options(hoshipdf_jni PRIVATE -fvisibility=hidden -Wall -Wextra -Werror)
target_link_options(hoshipdf_jni PRIVATE
    -Wl,--gc-sections -Wl,-z,max-page-size=16384 -Wl,--no-undefined
)
target_link_libraries(hoshipdf_jni PRIVATE dl)
