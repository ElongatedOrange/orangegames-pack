import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.*;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcReflectedResource;

/**
 * Compiles the pack's core shaders with every define set the game's own pipelines use.
 * Started by check_shaders.py with a client jar and its libraries on the class path.
 * Arguments: the directory with the version's shaders (core/, include/), then the pack's core directories.
 * Settings follow the client's GlslCompiler and its OpenGL backend (SPIR-V to GLSL 330).
 */
public class ShaderCompileCheck {
    /** What differs between graphics devices: the macros the client adds for them. */
    static final Map<String, List<String>> DEVICES = new LinkedHashMap<>();
    static {
        String zero = "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", base = "RENDERPEARL_INSTANCE_INDEX_INCLUDES_BASE_INSTANCE",
                explicit = "RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE";
        DEVICES.put("usual", List.of(zero, base));
        DEVICES.put("explicit depth", List.of(zero, base, explicit));
        DEVICES.put("old OpenGL", List.of());
    }

    static Path vanilla;
    static final Map<String, Path> overrides = new TreeMap<>();

    record Stage(Map<Integer, String> in, Map<Integer, String> out, Set<String> resources, String glsl) {}

    public static void main(String[] args) throws Exception {
        vanilla = Path.of(args[0]);
        for (int i = 1; i < args.length; i++)
            try (Stream<Path> files = Files.list(Path.of(args[i]))) {
                for (Path f : files.toList()) overrides.put(f.getFileName().toString(), f);
            }
        int pipelines = 0, failed = 0;
        Set<String> used = new TreeSet<>();
        for (Object pipeline : pipelines()) {
            Map<?, ?> shaders = (Map<?, ?>) call(pipeline, "getShaders");
            Map<String, String> files = new LinkedHashMap<>();
            for (var e : shaders.entrySet()) {
                boolean fragment = e.getKey().toString().equals("FRAGMENT");
                files.put(fragment ? "fragment" : "vertex", call(e.getValue(), "getPath").toString().replace("core/", "") + (fragment ? ".fsh" : ".vsh"));
            }
            if (files.values().stream().noneMatch(overrides::containsKey)) continue;
            used.addAll(files.values());
            Object defines = call(pipeline, "getShaderDefines");
            Map<String, String> macros = new TreeMap<>();
            ((Map<?, ?>) call(defines, "values")).forEach((k, v) -> macros.put(k.toString(), v.toString()));
            ((Collection<?>) call(defines, "flags")).forEach(f -> macros.put(f.toString(), ""));
            Set<String> known = new HashSet<>();
            for (Object layout : (Collection<?>) call(pipeline, "getBindGroupLayouts")) collectNames(layout, known);
            pipelines++;
            for (var device : DEVICES.entrySet()) {
                Map<String, String> all = new TreeMap<>(macros);
                device.getValue().forEach(m -> all.put(m, ""));
                String problem = check(files, all, known);
                if (problem == null) continue;
                failed++;
                System.out.println("FAIL " + call(pipeline, "getLocation") + " [" + device.getKey() + "] " + macros.keySet() + "\n     " + problem.strip().replace("\n", "\n     "));
            }
        }
        for (String file : overrides.keySet())
            if (!used.contains(file)) {
                failed++;
                System.out.println("FAIL " + file + ": no pipeline of this version uses it");
            }
        System.out.println(pipelines + " pipelines x " + DEVICES.size() + " devices, " + failed + " failures");
        System.exit(failed == 0 && pipelines > 0 ? 0 : 1);
    }

    static String check(Map<String, String> files, Map<String, String> macros, Set<String> known) throws Exception {
        try {
            Stage vertex = compile(files.get("vertex"), Shaderc.shaderc_glsl_vertex_shader, macros);
            Stage fragment = compile(files.get("fragment"), Shaderc.shaderc_glsl_fragment_shader, macros);
            for (var in : fragment.in.entrySet())
                if (!in.getValue().equals(vertex.out.get(in.getKey())))
                    return "location " + in.getKey() + ": fragment shader reads " + in.getValue() + ", vertex shader writes " + vertex.out.get(in.getKey());
            for (Stage stage : List.of(vertex, fragment))
                for (String name : stage.resources)
                    if (!known.contains(name)) return "the pipeline has no uniform " + name;
            // Core profile 3.3 has neither, so a device without the extension could not compile them.
            if (!macros.containsKey("RENDERPEARL_INSTANCE_INDEX_INCLUDES_BASE_INSTANCE") && vertex.glsl.contains("draw_parameters"))
                return "needs GL_ARB_shader_draw_parameters, which this device does not have";
            return null;
        } catch (IllegalStateException e) {
            return e.getMessage();
        }
    }

    static Stage compile(String file, int kind, Map<String, String> macros) throws Exception {
        Path path = overrides.getOrDefault(file, vanilla.resolve("core").resolve(file));
        long compiler = Shaderc.shaderc_compiler_initialize(), options = Shaderc.shaderc_compile_options_initialize();
        ShadercIncludeResolve resolve = ShadercIncludeResolve.create((user, requested, type, requesting, depth) -> {
            ShadercIncludeResult r = ShadercIncludeResult.calloc();
            String name = MemoryUtil.memASCII(requested);
            Path include = vanilla.resolve("include").resolve(name.replace("minecraft:", ""));
            try {
                r.content(MemoryUtil.memUTF8(Files.readString(include), false)).source_name(MemoryUtil.memUTF8(name, false));
            } catch (Exception e) {
                r.content(MemoryUtil.memUTF8("not found", false)).source_name(MemoryUtil.memUTF8("", false));
            }
            return r.address();
        });
        ShadercIncludeResultRelease release = ShadercIncludeResultRelease.create((user, result) -> {});
        ByteBuffer source = MemoryUtil.memUTF8(Files.readString(path, StandardCharsets.UTF_8), false);
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, 0, 4202496);
            Shaderc.shaderc_compile_options_set_auto_bind_uniforms(options, true);
            Shaderc.shaderc_compile_options_set_preserve_bindings(options, false);
            Shaderc.shaderc_compile_options_set_generate_debug_info(options);
            Shaderc.shaderc_compile_options_set_optimization_level(options, 0);
            macros.forEach((k, v) -> Shaderc.shaderc_compile_options_add_macro_definition(options, k, v));
            Shaderc.shaderc_compile_options_set_include_callbacks(options, resolve, release, 0L);
            long result = Shaderc.shaderc_compile_into_spv(compiler, source, kind, MemoryUtil.memUTF8(file), MemoryUtil.memUTF8("main"), options);
            if (Shaderc.shaderc_result_get_compilation_status(result) != 0)
                throw new IllegalStateException(Shaderc.shaderc_result_get_error_message(result));
            return reflect(file, Shaderc.shaderc_result_get_bytes(result));
        } finally {
            MemoryUtil.memFree(source);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
            resolve.free();
            release.free();
        }
    }

    static Stage reflect(String file, ByteBuffer spirv) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer p = stack.callocPointer(1), n = stack.callocPointer(1);
            ok(Spvc.spvc_context_create(p), file);
            long context = p.get(0);
            try {
                ok(Spvc.spvc_context_parse_spirv(context, spirv.asIntBuffer(), spirv.remaining() / 4, p), file);
                ok(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_GLSL, p.get(0), Spvc.SPVC_CAPTURE_MODE_COPY, p), file);
                long compiler = p.get(0);
                ok(Spvc.spvc_compiler_create_shader_resources(compiler, p), file);
                long resources = p.get(0);
                Map<Integer, String> in = variables(compiler, resources, Spvc.SPVC_RESOURCE_TYPE_STAGE_INPUT, p, n);
                Map<Integer, String> out = variables(compiler, resources, Spvc.SPVC_RESOURCE_TYPE_STAGE_OUTPUT, p, n);
                Set<String> names = new TreeSet<>();
                for (int type : new int[] {Spvc.SPVC_RESOURCE_TYPE_UNIFORM_BUFFER, Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE, Spvc.SPVC_RESOURCE_TYPE_SUBPASS_INPUT}) {
                    ok(Spvc.spvc_resources_get_resource_list_for_type(resources, type, p, n), file);
                    for (SpvcReflectedResource r : SpvcReflectedResource.create(p.get(0), (int) n.get(0))) names.add(r.nameString());
                }
                ok(Spvc.spvc_compiler_create_compiler_options(compiler, p), file);
                long options = p.get(0);
                Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_GLSL_VERSION, 330);
                Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_GLSL_ES, false);
                Spvc.spvc_compiler_install_compiler_options(compiler, options);
                if (Spvc.spvc_compiler_compile(compiler, p) != 0)
                    throw new IllegalStateException(file + ": no GLSL 330 for the OpenGL backend: " + Spvc.spvc_context_get_last_error_string(context));
                return new Stage(in, out, names, MemoryUtil.memUTF8(p.get(0)));
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    static Map<Integer, String> variables(long compiler, long resources, int kind, PointerBuffer p, PointerBuffer n) {
        ok(Spvc.spvc_resources_get_resource_list_for_type(resources, kind, p, n), "interface");
        Map<Integer, String> found = new TreeMap<>();
        for (SpvcReflectedResource r : SpvcReflectedResource.create(p.get(0), (int) n.get(0))) {
            long type = Spvc.spvc_compiler_get_type_handle(compiler, r.type_id());
            boolean flat = Spvc.spvc_compiler_has_decoration(compiler, r.id(), 14);
            found.put(Spvc.spvc_compiler_get_decoration(compiler, r.id(), 30),
                    (flat ? "flat " : "") + "type " + Spvc.spvc_type_get_basetype(type) + "x" + Spvc.spvc_type_get_vector_size(type));
        }
        return found;
    }

    static void ok(int code, String what) {
        if (code != 0) throw new IllegalStateException(what + ": SPIRV-Cross error " + code);
    }

    // The pipeline classes moved between versions, so everything goes by name.

    static Collection<Object> pipelines() throws Exception {
        Map<String, Object> found = new TreeMap<>();
        Class<?> table;
        try {
            table = Class.forName("net.minecraft.client.renderer.RenderPipelines"); // 26.3
            for (Object p : (List<?>) table.getMethod("requiredPipelines").invoke(null)) found.put(call(p, "getLocation").toString(), p);
        } catch (ClassNotFoundException e) { // 26.4
            table = Class.forName("net.minecraft.client.renderer.pipeline.RenderPipelines");
            Class<?> context = Class.forName("net.minecraft.client.renderer.ShaderManager$PipelineCompilationContext");
            Class<?> optionsClass = Class.forName("net.minecraft.client.renderer.state.OptionsRenderState");
            for (boolean transparency : new boolean[] {false, true}) {
                Object options = optionsClass.getConstructor().newInstance();
                optionsClass.getField("improvedTransparency").set(options, transparency);
                Object c = context.getConstructors()[0].newInstance(options, true);
                for (Object key : ((Stream<?>) table.getMethod("dynamicPipelinesToPrecompile", context).invoke(null, c)).toList()) {
                    Object p = call(key, "pipeline");
                    found.put(call(p, "getLocation").toString(), p);
                }
            }
        }
        return found.values();
    }

    static Object call(Object target, String method) throws Exception {
        return target.getClass().getMethod(method).invoke(target);
    }

    static void collectNames(Object layout, Set<String> names) throws Exception {
        for (Class<?> c = layout.getClass(); c != Object.class; c = c.getSuperclass())
            for (Field f : c.getDeclaredFields()) {
                f.setAccessible(true);
                if (f.get(layout) instanceof Collection<?> entries) for (Object e : entries) names.add(call(e, "name").toString());
            }
    }
}
