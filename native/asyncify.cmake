# SPDX-License-Identifier: LGPL-3.0-only
# No Binaryen C API, command-line tools, text parser or general optimizer.
set(binaryen_units
  asmjs/shared-constants
  ir/ExpressionAnalyzer ir/ExpressionManipulator ir/LocalGraph ir/LocalStructuralDominance
  ir/ReFinalize ir/drop ir/effects ir/eh-utils ir/intrinsics ir/lubs ir/metadata ir/module-utils
  ir/names ir/principal-type ir/properties ir/stack-utils ir/table-utils ir/type-updating
  passes/Asyncify passes/DeadCodeElimination passes/Flatten passes/ReorderLocals
  passes/SimplifyLocals passes/Strip passes/Vacuum passes/pass
  support/bits support/colors support/debug support/dfa_minimization support/file
  support/istring support/json support/name support/path support/safe_integer support/string
  support/threads support/utilities
  wasm/literal wasm/source-map wasm/wasm wasm/wasm-binary wasm/wasm-debug
  wasm/wasm-ir-builder wasm/wasm-stack wasm/wasm-stack-opts wasm/wasm-type wasm/wasm-type-shape)
list(TRANSFORM binaryen_units PREPEND "${JUSTCLANG_BINARYEN_DIR}/src/")
list(TRANSFORM binaryen_units APPEND ".cpp")
add_library(justclang_asyncify OBJECT asyncify.cpp ${binaryen_units})
target_include_directories(justclang_asyncify PRIVATE ${JNI_INCLUDE_DIRS}
  "${JUSTCLANG_BINARYEN_DIR}/src" "${JUSTCLANG_BINARYEN_DIR}/third_party/FP16/include")
target_compile_features(justclang_asyncify PRIVATE cxx_std_17)
target_compile_definitions(justclang_asyncify PRIVATE THROW_ON_FATAL)
set_target_properties(justclang_asyncify PROPERTIES CXX_VISIBILITY_PRESET hidden
  VISIBILITY_INLINES_HIDDEN YES POSITION_INDEPENDENT_CODE YES)
if(WIN32)
  target_compile_definitions(justclang_asyncify PRIVATE NOMINMAX WIN32_LEAN_AND_MEAN)
  target_compile_options(justclang_asyncify PRIVATE /EHsc /GR- /clang:-Oz)
else()
  if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    # Optimize only this small, closed set of objects together. Keep the LLVM
    # graph on ThinLTO and retain synchronous C++ exception handling.
    # Whole-program vtables require split LTO units across the entire link.
    target_compile_options(justclang_asyncify PRIVATE
      -flto=full -fno-semantic-interposition
      -fno-asynchronous-unwind-tables -fno-unwind-tables)
  endif()
  target_compile_options(justclang_asyncify PRIVATE -fexceptions -fno-rtti -Oz)
endif()
target_sources(gdcc_jni_probe PRIVATE $<TARGET_OBJECTS:justclang_asyncify>)
