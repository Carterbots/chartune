#pragma once

#include <cmath>
#include <cstdio>

namespace ctune_test {
inline int& failures() {
    static int count = 0;
    return count;
}
inline void check(bool condition, const char* expression, const char* file,
                  int line) {
    if (!condition) {
        std::printf("FAIL %s:%d: %s\n", file, line, expression);
        ++failures();
    }
}
inline void checkNear(double actual, double expected, double tolerance,
                      const char* expression, const char* file, int line) {
    if (std::fabs(actual - expected) > tolerance) {
        std::printf("FAIL %s:%d: %s (actual %.6f, expected %.6f)\n", file,
                    line, expression, actual, expected);
        ++failures();
    }
}
} // namespace ctune_test

#define CHECK(cond) ctune_test::check((cond), #cond, __FILE__, __LINE__)
#define CHECK_NEAR(actual, expected, tol) \
    ctune_test::checkNear((actual), (expected), (tol), #actual, __FILE__, __LINE__)

void run_suncalc_tests();
void run_scene_tests();
void run_package_tests();
