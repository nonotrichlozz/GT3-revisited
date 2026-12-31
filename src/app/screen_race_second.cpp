// A dual-screen handheld's second screen (platform/second_screen.h): the circuit, the meters, the
// times and the rear-view mirror of a live race.
// (Race screen code map: docs/dev/RACE.md.)

#include "app/screen_race_impl.h"
#include "render/gpu_context.h"

#include <array>
#include <cstring>

namespace gt3r::race_screen {

// The second screen's mirror: drawn into a small picture of its own and read back without making
// the GPU wait, so it reaches the second screen a frame or two after it was drawn.
struct RaceScreen::SecondMirror {
    static constexpr int kSlots = 3; // pictures on their way at once
    static constexpr u32 kBytes = u32(kSecondMirrorW) * u32(kSecondMirrorH) * 4;
    struct Slot {
        SDL_GPUTransferBuffer* buffer = nullptr;
        SDL_GPUFence* fence = nullptr; // set while its picture is on its way
    };
    render::GpuContext& ctx;
    SDL_GPUTexture* target = nullptr;
    std::array<Slot, kSlots> slots{};
    int next = 0; // the slot to fill next: the oldest picture on its way is the first one from here
    std::vector<u32> pixels;

    explicit SecondMirror(render::GpuContext& c) : ctx(c) {}
    ~SecondMirror() {
        SDL_GPUDevice* dev = ctx.device();
        for (Slot& s : slots) {
            if (s.fence) SDL_ReleaseGPUFence(dev, s.fence);
            if (s.buffer) SDL_ReleaseGPUTransferBuffer(dev, s.buffer);
        }
        if (target) SDL_ReleaseGPUTexture(dev, target);
    }
    SecondMirror(const SecondMirror&) = delete;
    SecondMirror& operator=(const SecondMirror&) = delete;

    bool make() {
        SDL_GPUDevice* dev = ctx.device();
        if (!target) {
            SDL_GPUTextureCreateInfo ti{};
            ti.type = SDL_GPU_TEXTURETYPE_2D;
            ti.format = render::GpuContext::kColorFormat; // RGBA bytes, as Android's bitmaps
            ti.usage = SDL_GPU_TEXTUREUSAGE_COLOR_TARGET | SDL_GPU_TEXTUREUSAGE_SAMPLER;
            ti.width = u32(kSecondMirrorW), ti.height = u32(kSecondMirrorH);
            ti.layer_count_or_depth = 1;
            ti.num_levels = 1;
            ti.sample_count = SDL_GPU_SAMPLECOUNT_1;
            target = SDL_CreateGPUTexture(dev, &ti);
        }
        for (Slot& s : slots) {
            if (s.buffer) continue;
            SDL_GPUTransferBufferCreateInfo bi{};
            bi.usage = SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD;
            bi.size = kBytes;
            s.buffer = SDL_CreateGPUTransferBuffer(dev, &bi);
            if (!s.buffer) return false;
        }
        pixels.resize(kBytes / 4);
        return target != nullptr;
    }

    // The newest picture that has arrived goes to the second screen.
    void deliver() {
        SDL_GPUDevice* dev = ctx.device();
        int newest = -1;
        for (int k = 0; k < kSlots; ++k) { // (oldest first: one still on its way holds the later ones back)
            const int i = (next + k) % kSlots;
            Slot& s = slots[size_t(i)];
            if (!s.fence) continue;
            if (!ctx.gles() && !SDL_QueryGPUFence(dev, s.fence)) break; // (OpenGL ES reads back at once)
            SDL_ReleaseGPUFence(dev, s.fence);
            s.fence = nullptr;
            newest = i;
        }
        if (newest < 0) return;
        SDL_GPUTransferBuffer* buffer = slots[size_t(newest)].buffer;
        if (const void* p = SDL_MapGPUTransferBuffer(dev, buffer, false)) {
            std::memcpy(pixels.data(), p, kBytes);
            SDL_UnmapGPUTransferBuffer(dev, buffer);
            for (u32& c : pixels) c |= 0xFF000000u; // (a texel's alpha is its reflectivity)
            platform::second_screen_mirror(pixels.data(), kSecondMirrorW, kSecondMirrorH);
        }
    }

    void draw(render::View3D& view3d, const render::Mat4& view, const render::Mat4& proj, const render::Vec3& eye,
              const std::vector<render::DrawItem>& items, const render::DrawOptions& options) {
        if (!make()) return;
        deliver();
        Slot& s = slots[size_t(next)];
        if (s.fence) return; // (the GPU is behind: the second screen keeps its last picture)
        SDL_GPUDevice* dev = ctx.device();
        SDL_GPUCommandBuffer* cmd = SDL_AcquireGPUCommandBuffer(dev);
        if (!cmd) return;
        if (!view3d.draw_to(target, kSecondMirrorW, kSecondMirrorH, view, proj, eye, items, options, cmd)) {
            SDL_SubmitGPUCommandBuffer(cmd);
            return;
        }
        SDL_GPUCopyPass* copy = SDL_BeginGPUCopyPass(cmd);
        SDL_GPUTextureRegion from{};
        from.texture = target;
        from.w = u32(kSecondMirrorW), from.h = u32(kSecondMirrorH), from.d = 1;
        SDL_GPUTextureTransferInfo to{};
        to.transfer_buffer = s.buffer;
        SDL_DownloadFromGPUTexture(copy, &from, &to);
        SDL_EndGPUCopyPass(copy);
        ctx.note_submit();
        s.fence = SDL_SubmitGPUCommandBufferAndAcquireFence(cmd);
        if (s.fence) next = (next + 1) % kSlots;
    }
};

void RaceScreen::draw_second_mirror(App& app, const render::Mat4& view, const render::Mat4& proj, const render::Vec3& eye,
                                    const render::DrawOptions& options) {
    if (!second_mirror_) second_mirror_ = std::make_shared<SecondMirror>(*app.gpu());
    second_mirror_->draw(*mirror_view_, view, proj, eye, items_, options);
}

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
