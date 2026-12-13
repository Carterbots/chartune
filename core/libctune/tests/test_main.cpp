#include <cstdio>

#include "test_harness.h"

int main() {
    run_suncalc_tests();
    run_scene_tests();
    run_package_tests();
    if (ctune_test::failures() == 0) {
        std::printf("all tests passed\n");
        return 0;
    }
    std::printf("%d check(s) failed\n", ctune_test::failures());
    return 1;
}
