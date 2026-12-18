# libtermarchy-rdp.so: termarchy_rdp.c com o FreeRDP e o OpenSSL ligados estaticamente (ver build-freerdp.sh, que os
# compila primeiro e configura isto com o seu prefixo). Só as funções JNI são exportadas, e o que elas não alcançam
# sai na ligação.
cmake_minimum_required(VERSION 3.13)
project(termarchy-rdp LANGUAGES C)

find_package(FreeRDP-Client CONFIG REQUIRED)

add_library(termarchy-rdp SHARED termarchy_rdp.c)
target_compile_options(termarchy-rdp PRIVATE -Wall -Os -ffunction-sections -fdata-sections -fvisibility=hidden
    -fno-unwind-tables -fno-asynchronous-unwind-tables)
target_link_libraries(termarchy-rdp PRIVATE freerdp-client jnigraphics)
target_link_options(termarchy-rdp PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map
    # relocações empacotadas (Android 6 e posteriores)
    -Wl,--pack-dyn-relocs=android
    # páginas de 16 KB (Android 15 e posteriores)
    -Wl,-z,max-page-size=16384)
