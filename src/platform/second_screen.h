#pragma once

// A dual-screen handheld's second screen: during a live race the circuit, the tachometer, the
// speed, the gear, the lap, the position, the times, the tyre gauge and the rear-view mirror are
// shown there, and the race's own picture leaves them out. Android only (android/.../SecondScreen.java
// draws it); elsewhere, and on a device with one screen, nothing is shown and second_screen_frame returns false.

#include "base/bytes.h"

#include <vector>

namespace gt3r::platform {

// The course, sent once per race build.
struct SecondCourse {
    std::vector<u32> map; // the game's course map picture, 0xAARRGGBB; empty: none
    int map_w = 0, map_h = 0;
    std::vector<float> line; // the road's centre line, a closed loop from the start line: x, y pairs in map pixels
};

// One frame of the race.
struct SecondFrame {
    float speed = 0; // km/h, or mph when `imperial`
    bool imperial = false;
    float rpm = 0;
    float tach_max_rpm = 8000;
    float shift_rpm = 0; // where the red band starts (0: none)
    int gear = 1;        // -1 R, 0 N
    int lap = 0;         // 0: this run shows none
    int laps = 0;        // 0: no total (time trial, free run)
    int position = 0, cars = 0; // position 0: not shown
    std::vector<float> car_points; // x, y pairs in map pixels, the player's first
    std::vector<float> marks;      // a point-to-point section's start and finish (x, y, x, y); empty: none
    std::vector<int> times;        // the times column: kind, lap number, value per line (race::HudTime)
    std::vector<u32> tyres;        // the tyre gauge, 0xRRGGBB: FL, FR, RL, RR; empty: none
};

void second_screen_course(const SecondCourse& course);
bool second_screen_frame(const SecondFrame& frame); // true: the second screen shows the race
// The rear-view mirror's picture: `w` x `h` RGBA texels, top row first (copied before this returns).
void second_screen_mirror(const u32* rgba, int w, int h);

} // namespace gt3r::platform
