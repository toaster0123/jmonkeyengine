/*
 * Copyright (c) 2026 jMonkeyEngine
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are
 * met:
 *
 * * Redistributions of source code must retain the above copyright
 *   notice, this list of conditions and the following disclaimer.
 *
 * * Redistributions in binary form must reproduce the above copyright
 *   notice, this list of conditions and the following disclaimer in the
 *   documentation and/or other materials provided with the distribution.
 *
 * * Neither the name of 'jMonkeyEngine' nor the names of its contributors
 *   may be used to endorse or promote products derived from this software
 *   without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
 * "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED
 * TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR
 * PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR
 * CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
 * EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO,
 * PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR
 * PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
 * LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
 * NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.jmonkeyengine.screenshottests.testframework;

import com.jme3.app.Application;
import com.jme3.app.SimpleApplication;
import com.jme3.app.state.AbstractAppState;
import com.jme3.app.state.AppState;
import com.jme3.material.MatParamTexture;
import com.jme3.material.Material;
import com.jme3.math.FastMath;
import com.jme3.scene.Geometry;
import com.jme3.post.Filter;
import com.jme3.post.FilterPostProcessor;
import com.jme3.post.SceneProcessor;
import com.jme3.renderer.Renderer;
import com.jme3.system.AppSettings;
import com.jme3.system.DisplayScaleUtils;
import com.jme3.system.JmeSystem;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import com.jme3.texture.Texture;
import com.jme3.texture.Texture2D;
import com.jme3.util.BufferUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import java.util.zip.CRC32;

/** Runs one existing screenshot test scenario with the common test driver. */
final class PlatformScenarioCapture extends AbstractAppState {
    private final TestDriver driver;
    private final Path output;
    private final String scenarioName;
    private final List<Integer> frames;
    private final List<Integer> diagnosticFrames;
    private final boolean stopWhenComplete;
    private TestContainingApp application;
    volatile boolean complete;

    private PlatformScenarioCapture(TestDriver driver, Path output, String scenarioName, List<Integer> frames,
            List<Integer> diagnosticFrames, boolean stopWhenComplete) {
        this.driver = driver;
        this.output = output;
        this.scenarioName = scenarioName;
        this.frames = frames;
        this.diagnosticFrames = diagnosticFrames;
        this.stopWhenComplete = stopWhenComplete;
    }

    static TestContainingApp create(String id, int index, Path output, String renderer, boolean stopWhenComplete) {
        return create(id, index, output, renderer, stopWhenComplete, false);
    }

    static TestContainingApp create(String id, int index, Path output, String renderer,
            boolean stopWhenComplete, boolean fixedOffscreenSize) {
        Supplier<ScreenshotTest> factory = ScreenshotSuite.all().get(id);
        if (factory == null) {
            throw new IllegalArgumentException("Unknown screenshot test: " + id);
        }
        ScreenshotTest test = factory.get();
        Scenario scenario = test.scenarios.get(index);
        List<Integer> frames = new ArrayList<>(test.framesToTakeScreenshotsOn);
        // Keep the test's frame 1 comparison intact. These extra frames tell us
        // whether a bad first image recovers without restarting the simulator app.
        boolean iosFog = fixedOffscreenSize
                && id.equals("org.jmonkeyengine.screenshottests.post.TestFog.testFog");
        boolean fogDisabled = iosFog && "1".equals(System.getenv("JME_SCREENSHOT_FOG_DISABLED"));
        boolean noDiffuseMipmaps = iosFog && "1".equals(System.getenv("JME_SCREENSHOT_DIFFUSE_NO_MIPS"));
        List<Integer> diagnosticFrames = iosFog && !fogDisabled && !noDiffuseMipmaps ? List.of(2, 4, 8) : List.of();
        List<Integer> driverFrames = new ArrayList<>(frames);
        driverFrames.addAll(diagnosticFrames);
        FastMath.rand.setSeed(0);
        int width = test.resolution.getWidth();
        int height = test.resolution.getHeight();
        // Ordinary offscreen tests have a fixed scene size. Explicit display-scale tests
        // still need the device's actual surface and normal scale handling.
        boolean useSceneSize = fixedOffscreenSize && !DisplayScaleUtils.isEmulatedScaleMode(test.displayScaleMode);
        TestDriver driver = new TestDriver(scenario.scenarioName, driverFrames) {
            private boolean diagnosticConfigured;

            @Override
            public void update(float tpf) {
                if (iosFog && !diagnosticConfigured) {
                    diagnosticConfigured = true;
                    SimpleApplication app = (SimpleApplication) getApplication();
                    traceTerrainTextures(app, noDiffuseMipmaps);
                    if (fogDisabled) {
                        disableFogFilter(app);
                    }
                }
                super.update(tpf);
            }

            private void disableFogFilter(SimpleApplication app) {
                boolean disabled = false;
                for (SceneProcessor processor : app.getViewPort().getProcessors()) {
                    if (processor instanceof FilterPostProcessor) {
                        List<Filter> filters = ((FilterPostProcessor) processor).getFilterList();
                        if (filters.size() != 1
                                || !"com.jme3.post.filters.FogFilter".equals(filters.get(0).getClass().getName())) {
                            throw new IllegalStateException("Expected one FogFilter in the Fog diagnostic scene");
                        }
                        filters.get(0).setEnabled(false);
                        disabled = true;
                    }
                }
                if (!disabled) {
                    throw new IllegalStateException("Fog diagnostic could not find the scene's FogFilter");
                }
                System.out.println("Fog diagnostic: filter explicitly disabled");
            }

            @Override
            protected void initialize(Application app) {
                if (!useSceneSize) {
                    super.initialize(app);
                    return;
                }
                // iOS rewrites context settings to the SDL window size. Only substitute the
                // scene size while the shared driver allocates its offscreen framebuffer.
                AppSettings contextSettings = app.getContext().getSettings();
                int deviceWidth = contextSettings.getWidth();
                int deviceHeight = contextSettings.getHeight();
                contextSettings.setResolution(width, height);
                try {
                    super.initialize(app);
                } finally {
                    contextSettings.setResolution(deviceWidth, deviceHeight);
                }
                System.out.printf("Screenshot target %dx%d (device %dx%d)%n", width, height,
                        deviceWidth, deviceHeight);
            }
        };
        driver.waitLatch = new CountDownLatch(1);
        PlatformScenarioCapture capture = new PlatformScenarioCapture(
                driver, output, scenario.scenarioName, frames, diagnosticFrames, stopWhenComplete);
        List<AppState> states = new ArrayList<>(Arrays.asList(scenario.states));
        states.add(driver);
        states.add(capture);
        TestContainingApp app = new TestContainingApp(states.toArray(new AppState[0])) {
            @Override
            public void reshape(int logicalWidth, int logicalHeight, int framebufferWidth, int framebufferHeight) {
                if (useSceneSize) {
                    super.reshape(width, height, width, height);
                } else {
                    super.reshape(logicalWidth, logicalHeight, framebufferWidth, framebufferHeight);
                }
            }

            @Override
            public void handleError(String message, Throwable cause) {
                IllegalStateException failure = new IllegalStateException(message, cause);
                failure.printStackTrace();
                onError.accept(failure);
                if (getContext() != null) {
                    stop(false);
                }
            }
        };
        capture.application = app;
        AppSettings settings = new AppSettings(true);
        settings.setRenderer(renderer);
        settings.setResolution(test.resolution.getWidth(), test.resolution.getHeight());
        settings.setDisplayScaleMode(test.displayScaleMode);
        settings.setAudioRenderer(null);
        settings.setUseInput(false);
        app.setSettings(settings);
        app.setShowSettings(false);
        return app;
    }

    @Override
    public void postRender() {
        if (complete || driver.waitLatch.getCount() != 0) {
            return;
        }
        try {
            Files.createDirectories(output);
            saveFrames(output, frames);
            if (!diagnosticFrames.isEmpty()) {
                Path diagnostics = output.resolve("diagnostic-frames");
                Files.createDirectories(diagnostics);
                saveFrames(diagnostics, diagnosticFrames);
                saveFogInput(diagnostics);
            }
            Path marker = output.resolve("complete.tmp");
            Files.writeString(marker, Integer.toString(frames.size()));
            Files.move(marker, output.resolve("complete"), StandardCopyOption.ATOMIC_MOVE);
            complete = true;
            if (stopWhenComplete) {
                application.stop(false);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Could not save screenshot in " + output, exception);
        }
    }

    private void saveFrames(Path directory, List<Integer> requestedFrames) throws IOException {
        for (int frame : requestedFrames) {
            Path screenshot = driver.screenshotsAtFrames.getScreenshotsAtFrame(scenarioName, frame)
                    .orElseThrow(() -> new IOException("Missing screenshot at frame " + frame));
            if (Files.size(screenshot) == 0) {
                throw new IOException("Empty screenshot at frame " + frame);
            }
            Files.copy(screenshot, directory.resolve("f" + frame + ".png"));
            Files.deleteIfExists(screenshot);
        }
    }

    /** Read the color input only after the ordinary screenshots have been saved. */
    private void saveFogInput(Path diagnostics) {
        Renderer renderer = application.getRenderer();
        FrameBuffer previous = renderer.getCurrentFrameBuffer();
        FrameBuffer probe = null;
        try {
            Texture2D sceneColor = null;
            for (SceneProcessor processor : application.getViewPort().getProcessors()) {
                if (processor instanceof FilterPostProcessor) {
                    sceneColor = ((FilterPostProcessor) processor).getFilterTexture();
                    break;
                }
            }
            if (sceneColor == null || sceneColor.getImage().getMultiSamples() > 1) {
                System.err.println("Fog diagnostic: no single-sample scene color texture");
                return;
            }
            int width = sceneColor.getImage().getWidth();
            int height = sceneColor.getImage().getHeight();
            probe = new FrameBuffer(width, height, 1);
            probe.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(sceneColor));
            ByteBuffer rgba = BufferUtils.createByteBuffer(width * height * 4);
            renderer.readFrameBuffer(probe, rgba);
            int chromatic = 0;
            for (int i = 0; i < rgba.capacity(); i += 4) {
                if (rgba.get(i) != rgba.get(i + 1) || rgba.get(i) != rgba.get(i + 2)) {
                    chromatic++;
                }
            }
            System.out.printf("Fog input diagnostic: %s %dx%d, %d chromatic pixels%n",
                    sceneColor.getImage().getFormat(), width, height, chromatic);
            try (OutputStream png = Files.newOutputStream(diagnostics.resolve("fog-input.png"))) {
                JmeSystem.writeImageFile(png, "png", rgba, width, height);
            }
        } catch (IOException | RuntimeException failure) {
            System.err.println("Fog diagnostic readback unavailable: " + failure);
        } finally {
            if (probe != null) {
                renderer.setFrameBuffer(previous);
                if (previous != null) {
                    renderer.setViewPort(0, 0, previous.getWidth(), previous.getHeight());
                }
                renderer.deleteFrameBuffer(probe);
            }
        }
    }

    private static void traceTerrainTextures(SimpleApplication app, boolean bypassMipmaps) {
        Set<Material> traced = Collections.newSetFromMap(new IdentityHashMap<>());
        app.getRootNode().depthFirstTraversal(spatial -> {
            if (!(spatial instanceof Geometry)) {
                return;
            }
            Geometry geometry = (Geometry) spatial;
            Material material = geometry.getMaterial();
            if (material == null || !material.getMaterialDef().getAssetName()
                    .endsWith("/TerrainLighting.j3md") || !traced.add(material)) {
                return;
            }
            for (var parameter : material.getParams()) {
                if (!(parameter instanceof MatParamTexture)) {
                    continue;
                }
                Texture texture = ((MatParamTexture) parameter).getTextureValue();
                Image img = texture == null ? null : texture.getImage();
                if (img == null) {
                    continue;
                }
                CRC32 crc = new CRC32();
                ByteBuffer data = img.getData() == null || img.getData().isEmpty() ? null : img.getData(0);
                if (data != null) {
                    ByteBuffer bytes = data.duplicate();
                    bytes.clear();
                    crc.update(bytes);
                }
                System.out.printf("Terrain diagnostic: %s %s %dx%d %s %s %08x%n",
                        parameter.getName(), img.getFormat(), img.getWidth(), img.getHeight(),
                        img.getColorSpace(), texture.getMinFilter(), crc.getValue());
                if (bypassMipmaps && parameter.getName().startsWith("DiffuseMap")) {
                    texture.setMinFilter(Texture.MinFilter.BilinearNoMipMaps);
                }
            }
        });
        if (bypassMipmaps) {
            System.out.println("Terrain diagnostic: diffuse mipmaps disabled");
        }
    }
}
