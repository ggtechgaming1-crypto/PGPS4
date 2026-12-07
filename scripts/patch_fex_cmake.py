with open("fex_src/CMakeLists.txt", "r") as f:
    s = f.read()
s = s.replace(
    'CMAKE_SYSTEM_NAME STREQUAL "Linux"',
    '(CMAKE_SYSTEM_NAME STREQUAL "Linux" OR CMAKE_SYSTEM_NAME STREQUAL "Android")'
)
with open("fex_src/CMakeLists.txt", "w") as f:
    f.write(s)
print("Patched fex_src/CMakeLists.txt for Android")
