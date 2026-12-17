"""Source wiring checks and host timing exercise. Requires Python 3 and g++ on Linux."""
from pathlib import Path
import tempfile, subprocess
root = Path(__file__).resolve().parents[1] / 'app/src/main'
def src(name):
    return (root / 'java/com/ggtech/pgps4' / (name + '.kt')).read_text()
cfg, ui, game, runtime, boot = map(src, ['GameConfigManager','SettingsTabsUi','GamePlayScreen','RuntimeEngine','GameBootManager'])
assert 'ResolutionOption("540p", 960, 540)' in runtime
assert 'if (saveDisplay && k == "global")' in cfg
assert ui.count('saveDisplay = true') == 1
assert 'saveDisplay = true' not in ui.split('fun AudioSystemSettingsTab')[1]
for key, field in [('internal_screen_width','internalScreenWidth'),('internal_screen_height','internalScreenHeight'),('window_width','windowWidth'),('window_height','windowHeight')]:
    assert f'putInt("global_{field}"' in cfg
    assert f'getInt("global_{field}"' in cfg + runtime
    assert f'int("{field}"' not in cfg
    assert f'gpu.put("{key}", cfg.{field}' in cfg
assert game.index('holder.setFixedSize(output.windowWidth, output.windowHeight)') < game.index('holder.addCallback')
assert 'surfaceSize = "${width}x$height"' in game
assert 'val effectivePacerFps = if (titleCompat) 0 else GameConfigManager.globalFpsTarget(ctx)' in boot
assert 'initialFpsLimit = effectivePacerFps' in boot
assert 'if (getThermalProfile(context) == "cool") 30 else 0' in cfg
assert 'if (getThermalProfile(context) in listOf("cool", "compat")) return "off"' in cfg
assert 'if (getThermalProfile(context) == "compat") return 60' in cfg
assert 'PGPS4_SKIP_PACER=' in boot
assert 'envp.contains("PGPS4_SKIP_PACER=1")' in src("BionicRuntimeService")
assert 'if (skipPacer) null else Thread' in src("BionicRuntimeService")
assert 'runtimeExitCode = code' in boot and 'GameBootManager.runtimeExitCode' in src("MainActivity")
assert 'activeConn !== conn || !ended.compareAndSet(false, true)' in src("BionicRuntimeClient")
print('Display and Cool mode wiring checks passed')
# Run only the existing timer with a fake acquire callback. No JNI or runtime loaded.
cpp = (root / 'cpp/pgps4_fps_pacer.cpp').read_text().split('bool install_got_hook')[0].replace('#include <jni.h>','')
cpp += """
}
int main() {
    g_orig_acquire.store(+[](void*) -> uint64_t {return 7;});
    for (int rate : {30, 0}) {
        g_target_fps.store(rate);
        auto start = now_monotonic_ns();
        for (int i=0;i<16;++i) if (hooked_acquire_next_image(nullptr)!=7) return 1;
        double elapsed = (now_monotonic_ns()-start)/1e9;
        printf("Target %d, 15 intervals: %.4fs\\n", rate, elapsed);
        if (rate == 30 && (elapsed < 0.49 || elapsed > 0.85)) return 2;
        if (!rate && elapsed > 0.2) return 3;
    }
}
"""
with tempfile.TemporaryDirectory() as tmp:
    exe = tmp + '/pacer'
    subprocess.run(['g++','-std=c++20','-pthread','-x','c++','-','-o',exe],input=cpp,text=True,check=True)
    subprocess.run([exe],check=True)

assert 'readbacksMode = 2, copyGPUBuffers = true' in cfg
assert 'cfg.readbacksMode.coerceIn(0, 2).toString()' in cfg
assert 'cfg.readbackLinearImages.toString()' in cfg
assert 'if (useTitleCompat(context, titleId)) return 60' in cfg
assert 'if (useTitleCompat(context, titleId)) return "off"' in cfg
assert 'GameBootManager.titleKey(playingBin)' in src('MainActivity')
assert 'GameConfigManager.setTitleCompat(screenCtx, titleId, enabled)' in game
assert 'cleanBrokenStubTomls' not in cfg and 'cfg.delete()' not in runtime
assert 'android.util.AtomicFile(file)' in cfg
assert 'writer !== target' in src('BachataControlServer')
assert 'val version = GameBootManager.getGpuLogVersion()' in game
assert 'lastWaitMs' in boot and 'regmem_stall' in boot
print('Profile, configuration, controller and diagnostic source checks passed')
assert 'name == "captainblood"' in cfg
assert 'copyGPUBuffers = cb == "A"' in cfg and 'if (cb in listOf("A", "B", "C", "D"))' in cfg
assert 'probe?.record(line)' in boot and 'Copy test report' in game
assert 'GameConfigManager.identifyGame(bin)' in src('MainActivity')
print("Captain profile and report wiring passed")
