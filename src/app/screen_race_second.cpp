// A dual-screen handheld's second screen (platform/second_screen.h): the circuit, the meters and
// the times of a live race.
// (Race screen code map: docs/dev/RACE.md.)

#include "app/screen_race_impl.h"

namespace gt3r::race_screen {

// A world point in the course map's pixels (the metres themselves on a course without a map).
void RaceScreen::second_point(float x, float z, std::vector<float>& out) const {
    float px = x, py = z;
    if (second_map_.w > 0) second_map_.to_pixel(x, z, px, py);
    out.push_back(px);
    out.push_back(py);
}

// The course for the second screen: the map picture of the game's mini-map, and the road's
// centre line in that picture's pixels (drawn sharp at any size).
void RaceScreen::load_second_screen(ByteSpan gtcm) {
    second_course_ = {};
    second_map_ = {};
    second_sent_ = false;
    CourseMapImage map;
    if (decode_course_map(gtcm, map)) {
        second_course_.map_w = int(map.w);
        second_course_.map_h = int(map.h);
        second_course_.map.reserve(map.rgba.size());
        // (the texture's words are 0xAABBGGRR, Android's 0xAARRGGBB)
        for (const u32 c : map.rgba)
            second_course_.map.push_back((c & 0xFF00FF00u) | ((c & 0xFFu) << 16) | ((c >> 16) & 0xFFu));
        map.rgba.clear();
        second_map_ = std::move(map);
    }
    const float length = track_ ? track_->length() : 0.0f;
    if (length > 0) {
        const int n = std::clamp(int(length / 4.0f), 64, 4000);
        second_course_.line.reserve(size_t(n) * 2);
        for (int i = 0; i < n; ++i) {
            const sim::Vec3 p = track_->point_at(length * float(i) / float(n));
            second_point(p.x, p.z, second_course_.line);
        }
    }
}

// Sends this frame to the second screen. True while it shows the race: the race's own picture
// then leaves out the mini-map, the meters, the position, the lap count, the times and the tyres.
bool RaceScreen::show_second_screen(const HudData& d) {
    if (!live_view() || preview_ || !track_) return false;
    if (!second_sent_) {
        platform::second_screen_course(second_course_);
        second_sent_ = true;
    }
    platform::SecondFrame f;
    f.imperial = d.imperial;
    f.speed = d.imperial ? d.speed_kmh / 1.609344f : d.speed_kmh;
    f.rpm = d.rpm;
    f.tach_max_rpm = std::floor((d.rev_limit_rpm + 1500.0f) / 1000.0f) * 1000.0f; // the HUD tachometer's scale
    f.shift_rpm = d.shift_rpm;
    f.gear = d.gear;
    // The lap and the position where this run's display has them.
    const int view = d.onboard ? 0 : 1;
    if (hud_row(d.mode, HudPart::LapCount, -1, view) && !d.hide_lap) {
        f.lap = std::max(d.lap, 1);
        f.laps = d.total_laps;
        if (f.laps > 0) f.lap = std::min(f.lap, f.laps);
    }
    if (hud_row(d.mode, HudPart::Rank, -1, view) && d.position >= 1 && d.cars > 1) {
        f.position = d.position;
        f.cars = d.cars;
    }
    for (const race::HudTime& t : race::hud_times(d, view)) f.times.insert(f.times.end(), {t.kind, t.lap, t.value});
    if (d.show_tires && (d.items & race::kItemTires) && hud_row(d.mode, HudPart::Tires, -1, view))
        for (const int level : d.tire_levels) {
            const SDL_Color c = race::Hud::tire_color(level);
            f.tyres.push_back(u32(c.r) << 16 | u32(c.g) << 8 | u32(c.b));
        }
    second_point(d.player_x, d.player_z, f.car_points);
    for (const auto& [x, z] : d.others) second_point(x, z, f.car_points);
    if (d.section) {
        second_point(d.section_start_x, d.section_start_z, f.marks);
        second_point(d.section_finish_x, d.section_finish_z, f.marks);
    }
    return platform::second_screen_frame(f);
}

} // namespace gt3r::race_screen
