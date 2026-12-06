cmake_minimum_required(VERSION 3.22.1)
project(booming_bs_tfc_tdf_runtime LANGUAGES C CXX ASM)

set(BS_TFC_TDF_BUILD_CLI OFF CACHE BOOL "" FORCE)

add_subdirectory(
  "${CMAKE_CURRENT_LIST_DIR}/../../../../native/bs-tfc-tdf-cpu-runtime"
  bs_tfc_tdf_runtime_build
)