# Dmc.Hellgate trainer -> libhellgate_trainer.so
# Self-contained: it finds the guest arena at runtime, so it does not link against
# libDmCRecomp.so and can be built without the recompiled game code.
cmake_minimum_required(VERSION 3.22.1)
project(HellgateTrainer LANGUAGES C)

add_library(hellgate_trainer SHARED
    "${CMAKE_CURRENT_LIST_DIR}/trainer.c"
    "${CMAKE_CURRENT_LIST_DIR}/trainer_jni.c"
    "${CMAKE_CURRENT_LIST_DIR}/stack_hook.c"
    "${CMAKE_CURRENT_LIST_DIR}/ue3.c"
    "${CMAKE_CURRENT_LIST_DIR}/engine_patch.c")
set_target_properties(hellgate_trainer PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)
target_compile_definitions(hellgate_trainer PRIVATE _GNU_SOURCE _FILE_OFFSET_BITS=64)
target_compile_options(hellgate_trainer PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)
target_link_libraries(hellgate_trainer PRIVATE log dl m)
