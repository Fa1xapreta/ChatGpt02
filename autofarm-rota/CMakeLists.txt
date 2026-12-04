cmake_minimum_required(VERSION 3.16)
project(AutoFarmRoute LANGUAGES CXX)

add_library(AutoFarmRoute SHARED AutoFarmRoute.cpp)
target_compile_features(AutoFarmRoute PRIVATE cxx_std_17)
target_compile_definitions(AutoFarmRoute PRIVATE AUTOFARM_BUILD_DLL)
set_target_properties(AutoFarmRoute PROPERTIES OUTPUT_NAME "PROJECT" PREFIX "")

include(CTest)
if(BUILD_TESTING)
    add_executable(RouteTests tests/RouteTests.cpp)
    target_link_libraries(RouteTests PRIVATE AutoFarmRoute)
    target_compile_features(RouteTests PRIVATE cxx_std_17)
    add_test(NAME RouteTests COMMAND RouteTests
        "${CMAKE_CURRENT_SOURCE_DIR}/system/PROJECT.ini"
        "${CMAKE_CURRENT_BINARY_DIR}/edited-route.ini")
endif()
