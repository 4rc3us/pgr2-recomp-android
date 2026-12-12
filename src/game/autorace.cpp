// Opt-in autonomous full-race driver (for automated end-to-end verification on Android / desktop).
// Disabled by default so normal manual touch/gamepad gameplay is completely unaffected.
// Enable via environment variable PGR2_AUTORACE=1 or presence of a trigger file:
//   - <ExeDir>/autorace (on Android: /sdcard/pgr2/autorace)
//
// When enabled:
//   1. Navigates from Boot -> Title ("PRESS START") -> Profile -> Single Player ->
//      Kudos World Series -> Compact Sports -> Event 1 (Florence Duomo 2, 2 laps) ->
//      MINI Cooper S -> Auto -> Novice -> Start Race -> Starting Grid -> Green Light.
//   2. Once in a real race (0x38384C == 0 && 0x383814 > 0), lets PGR2's own built-in AI driver
//      (sub_000BECF0 + sub_00016070 + sub_00016520) steer, accelerate, brake and shift player 1's car
//      while keeping player 1's car in human mode (0) everywhere else (HUD, camera, lap counter,
//      Kudos scoring, finish line trigger, and post-race results screen all run identically to manual play).
//   3. Logs telemetry at every lap, presses Continue on the post-race results screen, and emits
//      "autorace: RETURNED_TO_MENU" once PGR2 cleanly exits the race back to the frontend menus.

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>

#include "app/app.h"
#include "core/input.h"
#include "core/log.h"
#include "kernel/kernel.h"
#include "xdk/hle.h"

namespace pgr2 {

namespace {

enum class Phase : int {
    kBootWait = 0,
    kMenuNav,
    kRacing,
    kFinishWait,
    kPostRaceExit,
    kDone,
};

std::atomic<bool> g_autorace_enabled{false};
std::atomic<int> g_phase{int(Phase::kBootWait)};
std::atomic<bool> g_ai_active{false};

float ReadGuestFloat(uint32_t va) {
    uint32_t bits = kernel::R32(va);
    float f = 0.0f;
    std::memcpy(&f, &bits, 4);
    return std::isfinite(f) ? f : 0.0f;
}

bool GuestReady() {
    return kernel::HostPtr(0x383814u) != nullptr && kernel::HostPtr(0x49E258u) != nullptr;
}

bool ShouldAiDriveCar(uint32_t car) {
    if (!g_autorace_enabled.load(std::memory_order_relaxed)) return false;
    if (!GuestReady()) return false;
    // Only drive in a real race (not the title attract demo)
    if (kernel::G<uint8_t>(0x38384Cu) != 0) return false;
    if (kernel::R32(0x383814u) == 0) return false;
    uint32_t p1 = kernel::R32(0x49E258u);
    if (p1 > 7) return false;
    if (car != 0x2973B0u + p1 * 0x6990u) return false;
    // Only take over while car is in human control mode (0)
    return kernel::R32(car + 0x19C8u) == 0;
}

}  // namespace

void AutoRaceInit() {
    bool on = false;
    if (const char* e = std::getenv("PGR2_AUTORACE"); e && *e == '1') {
        on = true;
    }
    std::error_code ec;
    if (!on && std::filesystem::exists(app::ExeDir() / "autorace", ec)) {
        on = true;
    }
#ifdef __ANDROID__
    if (!on && std::filesystem::exists("/sdcard/pgr2/autorace", ec)) {
        on = true;
    }
#endif
    g_autorace_enabled.store(on, std::memory_order_relaxed);
    if (on) {
        LOGI("autorace: ENABLED (autonomous full race mode)");
    }
}

void AutoRacePad(int port, input::Pad& pad) {
    if (port != 0 || !g_autorace_enabled.load(std::memory_order_relaxed)) return;
    if (!GuestReady()) return;

    using Clock = std::chrono::steady_clock;
    static Clock::time_point t_start = Clock::now();
    static Clock::time_point t_last_press = t_start;
    static Clock::time_point t_last_log = t_start;
    static Clock::time_point t_finish_seen = t_start;
    static uint32_t press_seq = 0;
    static int32_t last_lap = -99;
    static bool saw_green_light = false;

    auto now = Clock::now();
    double since_start = std::chrono::duration<double>(now - t_start).count();

    uint8_t demo = kernel::G<uint8_t>(0x38384Cu);
    uint32_t race_type = kernel::R32(0x383814u);
    uint8_t green_light = kernel::G<uint8_t>(0x383848u);
    uint32_t total_laps = kernel::R32(0x383830u);
    uint32_t num_cars = kernel::R32(0x383818u);
    uint32_t car = kernel::R32(0x49E258u);
    if (car > 7) car = 0;

    uint32_t rec = 0x39B000u + car * 0x2498u;
    int16_t lap = int16_t(kernel::R32(rec + 0x334u) & 0xFFFFu);
    uint32_t pos = kernel::R32(rec + 0x33Cu);
    uint32_t finished_car = kernel::R32(rec + 0x2360u);
    int32_t kudos = int32_t(kernel::R32(rec + 0x23DCu));
    uint8_t results_done = kernel::G<uint8_t>(0x383984u);
    uint8_t race_won = kernel::G<uint8_t>(0x383A58u);
    float speed_ms = ReadGuestFloat(0x298D50u + car * 0x6990u);
    uint32_t ctrl_mode = kernel::R32(0x2973B0u + car * 0x6990u + 0x19C8u);

    bool in_real_race = (demo == 0 && race_type > 0);
    bool race_underway = in_real_race && (green_light != 0 || (lap >= 0 && std::fabs(speed_ms) > 1.0f));

    Phase ph = Phase(g_phase.load(std::memory_order_relaxed));

    if (ph == Phase::kBootWait) {
        if (since_start >= 2.5) {
            g_phase.store(int(Phase::kMenuNav), std::memory_order_relaxed);
            t_last_press = now;
            LOGI("autorace: PHASE MENU_NAV (demo=%u race_type=%u)", demo, race_type);
        }
        return;
    }

    if (ph == Phase::kMenuNav) {
        if (race_underway) {
            g_phase.store(int(Phase::kRacing), std::memory_order_relaxed);
            g_ai_active.store(true, std::memory_order_relaxed);
            t_last_log = now;
            last_lap = lap;
            saw_green_light = (green_light != 0);
            LOGI("autorace: RACE_STARTED type=%u cars=%u laps=%u car=%u lap=%d green=%u mode=%u",
                 race_type, num_cars, total_laps, car, int(lap), green_light, ctrl_mode);
            return;
        }

        // Periodic button pulses to progress cleanly through Title -> Profile -> KWS Event 1 -> Grid
        double period = in_real_race ? 2.0 : (demo ? 1.4 : 1.25);
        double dt_press = std::chrono::duration<double>(now - t_last_press).count();
        if (dt_press >= period) {
            t_last_press = now;
            press_seq++;
            LOGI("autorace: menu pulse #%u (%s) demo=%u race_type=%u green=%u lap=%d",
                 press_seq, (demo && (press_seq & 1)) ? "START" : "A",
                 demo, race_type, green_light, int(lap));
        }

        double held = std::chrono::duration<double>(now - t_last_press).count();
        if (press_seq > 0 && held < 0.18) {
            pad.connected = true;
            if (demo && (press_seq & 1)) {
                pad.buttons |= uint16_t(1u << input::kStart);
            } else {
                pad.analog[0] = 255;  // A button
            }
        }
        return;
    }

    if (ph == Phase::kRacing) {
        if (green_light != 0) saw_green_light = true;

        bool crossed_finish = (finished_car != 0) ||
                              (total_laps > 0 && lap >= int32_t(total_laps)) ||
                              (results_done != 0);

        double dt_log = std::chrono::duration<double>(now - t_last_log).count();
        if (int32_t(lap) != last_lap || dt_log >= 2.0 || crossed_finish) {
            last_lap = lap;
            t_last_log = now;
            LOGI("autorace: RACING lap=%d/%u pos=%u/%u speed=%.1f km/h kudos=%d finished=%u results=%u won=%u mode=%u",
                 int(lap) + 1, total_laps, pos + 1, num_cars, std::fabs(speed_ms) * 3.6f,
                 kudos, finished_car, results_done, race_won, ctrl_mode);
        }

        if (crossed_finish && (saw_green_light || results_done != 0 || finished_car != 0)) {
            g_phase.store(int(Phase::kFinishWait), std::memory_order_relaxed);
            t_finish_seen = now;
            LOGI("autorace: FINISH_LINE_CROSSED pos=%u/%u lap=%d/%u kudos=%d won=%u results=%u",
                 pos + 1, num_cars, int(lap), total_laps, kudos, race_won, results_done);
        }
        return;
    }

    if (ph == Phase::kFinishWait) {
        double dt_fin = std::chrono::duration<double>(now - t_finish_seen).count();
        double dt_log = std::chrono::duration<double>(now - t_last_log).count();
        if (dt_log >= 2.0) {
            t_last_log = now;
            LOGI("autorace: FINISH_WAIT t=%.1fs pos=%u/%u kudos=%d won=%u results=%u speed=%.1f km/h",
                 dt_fin, pos + 1, num_cars, kudos, race_won, results_done, std::fabs(speed_ms) * 3.6f);
        }
        if ((results_done != 0 && dt_fin >= 3.5) || dt_fin >= 15.0) {
            g_phase.store(int(Phase::kPostRaceExit), std::memory_order_relaxed);
            t_last_press = now;
            t_last_log = now;
            press_seq = 0;
            LOGI("autorace: AUTORACE_COMPLETE pos=%u/%u laps=%u kudos=%d won=%u results=%u",
                 pos + 1, num_cars, total_laps, kudos, race_won, results_done);
        }
        return;
    }

    if (ph == Phase::kPostRaceExit) {
        if (!in_real_race && press_seq > 0) {
            g_phase.store(int(Phase::kDone), std::memory_order_relaxed);
            LOGI("autorace: RETURNED_TO_MENU demo=%u race_type=%u", demo, race_type);
            return;
        }
        double dt_press = std::chrono::duration<double>(now - t_last_press).count();
        if (dt_press >= 2.0 && press_seq < 6) {
            t_last_press = now;
            press_seq++;
            LOGI("autorace: post-race Continue pulse #%u (A) race_type=%u results=%u",
                 press_seq, race_type, results_done);
        }
        double held = std::chrono::duration<double>(now - t_last_press).count();
        if (press_seq > 0 && held < 0.18 && in_real_race) {
            pad.connected = true;
            pad.analog[0] = 255;  // A button on Continue
        }
        return;
    }
}

}  // namespace pgr2

// AI driver brain step (sub_000BECF0: ecx = car + 0x6740, [ecx] = car pointer).
// When opt-in autorace is active, briefly present player 1's car as mode 1 (AI) so PGR2's built-in
// racing AI computes steering, throttle, braking, cornering speeds and overtaking cleanly.
X86_EXTERN_FUNC(__imp__sub_000BECF0);
X86_FUNC(sub_000BECF0) {
    uint32_t ai_obj = ctx.ecx;
    uint32_t car = ai_obj ? kernel::R32(ai_obj) : 0;
    bool ai = pgr2::ShouldAiDriveCar(car);
    if (ai) kernel::W32(car + 0x19C8u, 1u);
    __imp__sub_000BECF0(ctx, base);
    if (ai) kernel::W32(car + 0x19C8u, 0u);
}

// Car control input dispatcher (sub_00016070: ecx = car pointer).
// Copies the AI driver's output (car + 0x6744) into the car's live controls (car + 0x1BB8)
// instead of reading gamepad axes when opt-in autorace is active.
X86_EXTERN_FUNC(__imp__sub_00016070);
X86_FUNC(sub_00016070) {
    uint32_t car = ctx.ecx;
    bool ai = pgr2::ShouldAiDriveCar(car);
    if (ai) kernel::W32(car + 0x19C8u, 1u);
    __imp__sub_00016070(ctx, base);
    if (ai) kernel::W32(car + 0x19C8u, 0u);
}

// Automatic transmission check (sub_00016520: ecx = car pointer).
// Ensures automatic gear shifting for the AI-driven player car even if the saved profile prefers manual.
X86_EXTERN_FUNC(__imp__sub_00016520);
X86_FUNC(sub_00016520) {
    uint32_t car = ctx.ecx;
    bool ai = pgr2::ShouldAiDriveCar(car);
    if (ai) kernel::W32(car + 0x19C8u, 1u);
    __imp__sub_00016520(ctx, base);
    if (ai) kernel::W32(car + 0x19C8u, 0u);
}
