// Host readback test of the production native compositor and the production 2D layer shader.
// Inputs are already-resolved textures. This does NOT exercise TimelineEngine, JNI or MediaCodec.
#include "render/NextGenGpuCompositionEngine.h"
#include <array>
#include <cstdlib>
#include <cstdio>
#include <fstream>
#include <iterator>
#include <stdexcept>
#include <string>
#include <vector>

using namespace ah_engine;
using Pixel = std::array<unsigned char, 4>;
constexpr Pixel red{255, 0, 0, 255}, green{0, 255, 0, 255}, blue{0, 0, 255, 255}, clear{};
#define REQUIRE(expr) do { if (!(expr)) throw std::runtime_error(#expr); } while (false)

static GLuint texture(Pixel color) {
    GLuint id;
    glGenTextures(1, &id);
    glBindTexture(GL_TEXTURE_2D, id);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, color.data());
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    return id;
}

static Pixel sample(int x) {
    Pixel color;
    glReadPixels(x, 16, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, color.data());
    REQUIRE(glGetError() == GL_NO_ERROR);
    return color;
}

static void testOrder() {
    NextGenGpuCompositionEngine engine;
    REQUIRE(engine.init());
    engine.resize(32, 32);
    // Submission vector stays fixed, in a different order from the Z ranks.
    std::vector<RenderLayer> layers(3);
    auto &pip = layers[0], &shape = layers[1], &movie = layers[2];
    pip.id = 42; pip.type = LayerType::VIDEO; pip.textureId = texture(red); pip.zOrder = 10;
    shape.id = 9; shape.type = LayerType::IMAGE_STICKER; shape.textureId = texture(blue); shape.zOrder = 20;
    movie.id = 71; movie.type = LayerType::BASE_VIDEO; movie.textureId = texture(green); movie.zOrder = 0;
    GLuint readback;
    glGenFramebuffers(1, &readback);
    auto frame = [&](const char *label, Pixel center, Pixel edge) {
        REQUIRE(engine.beginOffscreen());
        engine.renderFrame(layers);
        GLuint result = engine.endOffscreen();
        REQUIRE(result != 0);
        glBindFramebuffer(GL_FRAMEBUFFER, readback);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, result, 0);
        REQUIRE(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
        const auto c = sample(16), e = sample(2);
        std::printf("%s: center=(%d,%d,%d,%d) edge=(%d,%d,%d,%d)\n", label,
            c[0], c[1], c[2], c[3], e[0], e[1], e[2], e[3]);
        REQUIRE(c == center && e == edge);
    };
    frame("initial stack", blue, blue);
    shape.zOrder = 5; frame("step backward", red, red);
    shape.zOrder = 20; frame("step forward", blue, blue);
    movie.zOrder = 30; frame("to front", green, green);
    movie.zOrder = 0; frame("to back", blue, blue);
    shape.isVisible = false; frame("hide shape", red, red);
    pip.isVisible = false; frame("hide PIP", green, green);
    movie.isVisible = false; frame("all hidden", clear, clear);
    shape.isVisible = true; frame("show shape", blue, blue);
    movie.isVisible = true; movie.zOrder = 30; movie.scaleX = movie.scaleY = 0.5f;
    frame("scaled movie in front", green, blue);
    glDeleteFramebuffers(1, &readback);
    for (auto &layer : layers) glDeleteTextures(1, &layer.textureId);
}

static GLuint compile(GLenum type, const char *path) {
    std::ifstream input(path);
    REQUIRE(input.good());
    std::string text{std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
    const char *source = text.c_str();
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ok;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[4096]{};
        glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
        throw std::runtime_error(log);
    }
    return shader;
}

static void testProcessedAlpha(const char *vertex, const char *fragment) {
    GLuint program = glCreateProgram();
    for (auto shader : {compile(GL_VERTEX_SHADER, vertex), compile(GL_FRAGMENT_SHADER, fragment)}) {
        glAttachShader(program, shader);
        glDeleteShader(shader);
    }
    glLinkProgram(program);
    GLint linked;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    REQUIRE(linked);
    glUseProgram(program);
    auto uniform = [&](const char *name) { return glGetUniformLocation(program, name); };
    const GLfloat identity[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    glUniformMatrix4fv(uniform("uMVPMatrix"), 1, GL_FALSE, identity);
    glUniformMatrix4fv(uniform("uTexMatrix"), 1, GL_FALSE, identity);
    for (const char *key : {"uOpacity", "uContrast", "uSaturation"}) glUniform1f(uniform(key), 1);
    const GLfloat quad[]{-1,-1,0,0, 1,-1,1,0, -1,1,0,1, 1,1,1,1};
    GLuint buffer;
    glGenBuffers(1, &buffer);
    glBindBuffer(GL_ARRAY_BUFFER, buffer);
    glBufferData(GL_ARRAY_BUFFER, sizeof(quad), quad, GL_STATIC_DRAW);
    auto attr = [&](const char *name, size_t offset) {
        GLint loc = glGetAttribLocation(program, name);
        REQUIRE(loc >= 0);
        glEnableVertexAttribArray(loc);
        glVertexAttribPointer(loc, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), reinterpret_cast<const void *>(offset));
    };
    attr("aPosition", 0); attr("aTextureCoord", 2 * sizeof(GLfloat));
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glViewport(0, 0, 32, 32);
    glActiveTexture(GL_TEXTURE0);
    glUniform1i(uniform("uTexture"), 0);
    GLuint tex = texture(clear); // just the uncovered texel of a processed video layer
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    for (int preserve : {0, 1}) {
        glClearColor(0, 0, 1, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glUniform1f(uniform("uPreserveAlpha"), static_cast<float>(preserve));
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        const Pixel black{0, 0, 0, 255};
        REQUIRE(sample(16) == (preserve ? blue : black));
        std::printf("PASS processed alpha %d: %s\n", preserve, preserve ? "blue layer revealed" : "old opaque black reproduced");
    }
    glDeleteBuffers(1, &buffer);
    glDeleteTextures(1, &tex);
    glDeleteProgram(program);
}

int main(int argc, char **argv) try {
    REQUIRE(argc == 3);
    EGLDisplay display;
    if (std::getenv("LAYER_TEST_SWIFTSHADER")) {
        using GetDisplay = EGLDisplay (*)(EGLenum, void *, const EGLint *);
        auto get = reinterpret_cast<GetDisplay>(eglGetProcAddress("eglGetPlatformDisplayEXT"));
        REQUIRE(get);
        // EGL_PLATFORM_ANGLE + TYPE_VULKAN + DEVICE_TYPE_SWIFTSHADER; no window system needed.
        EGLint attributes[]{0x3203, 0x3450, 0x3209, 0x3487, EGL_NONE};
        display = get(0x3202, nullptr, attributes);
    } else {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    }
    REQUIRE(display != EGL_NO_DISPLAY && eglInitialize(display, nullptr, nullptr));
    EGLint attrs[]{EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLint count;
    EGLConfig config;
    REQUIRE(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    EGLint size[]{EGL_WIDTH, 32, EGL_HEIGHT, 32, EGL_NONE}, version[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    auto surface = eglCreatePbufferSurface(display, config, size);
    auto context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    REQUIRE(eglMakeCurrent(display, surface, surface, context));
    std::printf("Renderer: %s\n", glGetString(GL_RENDERER));
    testOrder();
    testProcessedAlpha(argv[1], argv[2]);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    return 0;
} catch (const std::exception &e) {
    std::fprintf(stderr, "FAIL: %s (EGL 0x%x)\n", e.what(), eglGetError());
    return 1;
}
