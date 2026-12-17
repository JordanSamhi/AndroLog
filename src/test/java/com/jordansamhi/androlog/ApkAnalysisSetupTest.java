package com.jordansamhi.androlog;

import org.junit.After;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.iface.MultiDexContainer;
import org.jf.dexlib2.iface.DexFile;
import org.jf.dexlib2.immutable.ImmutableClassDef;
import org.jf.dexlib2.immutable.ImmutableDexFile;
import org.jf.dexlib2.writer.io.MemoryDataStore;
import org.jf.dexlib2.writer.pool.DexPool;
import org.objectweb.asm.ClassWriter;
import soot.*;
import soot.baf.BafASMBackend;
import soot.jimple.*;
import soot.options.Options;
import soot.tagkit.BytecodeOffsetTag;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class ApkAnalysisSetupTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    @After public void resetScene() { G.reset(); }

    @Test public void loadsClassesFromEveryDexInAnApk() throws Exception {
        Path root = temporary.newFolder("multidex").toPath();
        Path platforms = root.resolve("platforms");
        Path platform = Files.createDirectories(platforms.resolve("android-1"));
        // Provide basic Java classes without requiring a locally installed Android SDK.
        try (ZipOutputStream jar = new ZipOutputStream(Files.newOutputStream(platform.resolve("android.jar")))) {
            for (String name : new String[]{"java/lang/Object", "java/lang/String", "java/lang/Throwable"}) {
                ClassWriter writer = new ClassWriter(0);
                writer.visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null,
                        name.equals("java/lang/Object") ? null : "java/lang/Object", null);
                writer.visitEnd();
                jar.putNextEntry(new ZipEntry(name + ".class"));
                jar.write(writer.toByteArray());
                jar.closeEntry();
            }
        }
        Path apk = root.resolve("fixture.apk");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(apk))) {
            addDex(zip, "classes.dex", "Lexample/Primary;");
            addDex(zip, "classes2.dex", "Lexample/Secondary;");
            addDex(zip, "classes3.dex", "Lexample/Tertiary;");
        }
        ApkAnalysisSetup.initialize(platforms.toString(), apk, root.resolve("output"));
        for (String name : new String[]{"example.Primary", "example.Secondary", "example.Tertiary"}) {
            assertTrue(name + " must be loaded from its DEX", Scene.v().containsClass(name));
            assertFalse(name + " must not be a phantom", Scene.v().getSootClass(name).isPhantom());
            assertTrue(name + " must be an application class", Scene.v().getSootClass(name).isApplicationClass());
        }
        PackManager.v().runPacks();
        PackManager.v().writeOutput();
        Set<String> exported = new HashSet<>();
        try (java.util.stream.Stream<Path> files = Files.walk(root.resolve("output"))) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                if (!file.toString().endsWith(".apk") && !file.toString().endsWith(".dex")) continue;
                MultiDexContainer<? extends DexFile> dex = DexFileFactory.loadDexContainer(file.toFile(), Opcodes.forApi(26));
                for (String entry : dex.getDexEntryNames()) {
                    for (org.jf.dexlib2.iface.ClassDef clazz : dex.getEntry(entry).getDexFile().getClasses()) {
                        exported.add(clazz.getType());
                    }
                }
            }
        }
        assertEquals("Exported classes must match all input DEX classes",
                new HashSet<>(Arrays.asList("Lexample/Primary;", "Lexample/Secondary;", "Lexample/Tertiary;")), exported);
    }

    private static void addDex(ZipOutputStream zip, String entry, String type) throws Exception {
        ImmutableClassDef clazz = new ImmutableClassDef(type, Modifier.PUBLIC, "Ljava/lang/Object;",
                Collections.emptyList(), null, Collections.emptySet(), Collections.emptyList(), Collections.emptyList());
        ImmutableDexFile dex = new ImmutableDexFile(Opcodes.forApi(26), Collections.singleton(clazz));
        MemoryDataStore bytes = new MemoryDataStore();
        DexPool.writeTo(bytes, dex);
        zip.putNextEntry(new ZipEntry(entry));
        zip.write(bytes.getData());
        zip.closeEntry();
        bytes.close();
    }

    @Test public void syntheticInterfaceCastsDoNotThrowButExplicitAndClassCastsStillDo() throws Exception {
        G.reset();
        Options.v().set_allow_phantom_refs(true);
        Options.v().setPhaseOption("bb", "enabled:false");
        SootClass object = new SootClass("java.lang.Object", Modifier.PUBLIC);
        Scene.v().addClass(object);
        SootClass runnable = new SootClass("java.lang.Runnable", Modifier.PUBLIC | Modifier.INTERFACE | Modifier.ABSTRACT);
        runnable.setSuperclass(object);
        Scene.v().addClass(runnable);
        SootClass string = new SootClass("java.lang.String", Modifier.PUBLIC);
        string.setSuperclass(object);
        Scene.v().addClass(string);
        SootClass fixture = new SootClass("example.CastFixture", Modifier.PUBLIC);
        fixture.setSuperclass(object);
        Scene.v().addClass(fixture);
        fixture.setApplicationClass();
        for (String name : new String[]{"synthetic", "explicit", "classCast"}) {
            RefType target = "classCast".equals(name) ? string.getType() : runnable.getType();
            SootMethod method = new SootMethod(name, Collections.singletonList(object.getType()), target,
                    Modifier.PUBLIC | Modifier.STATIC);
            fixture.addMethod(method);
            JimpleBody body = Jimple.v().newBody(method);
            method.setActiveBody(body);
            Local input = Jimple.v().newLocal("input", object.getType());
            Local result = Jimple.v().newLocal("result", target);
            Collections.addAll(body.getLocals(), input, result);
            AssignStmt cast = Jimple.v().newAssignStmt(result, Jimple.v().newCastExpr(input, target));
            if ("explicit".equals(name)) cast.addTag(new BytecodeOffsetTag(4));
            Collections.addAll(body.getUnits(),
                    Jimple.v().newIdentityStmt(input, Jimple.v().newParameterRef(object.getType(), 0)),
                    cast, Jimple.v().newReturnStmt(result));
            ApkAnalysisSetup.preserveInterfaceAssignments(body);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new BafASMBackend(fixture, Options.java_version_1_8).generateClassFile(bytes);
        Class<?> generated = new ClassLoader(getClass().getClassLoader()) {
            Class<?> loadFixture() { return defineClass(fixture.getName(), bytes.toByteArray(), 0, bytes.size()); }
        }.loadFixture();
        Object input = new Object();
        assertSame(input, generated.getMethod("synthetic", Object.class).invoke(null, input));
        for (String name : new String[]{"explicit", "classCast"}) {
            try {
                generated.getMethod(name, Object.class).invoke(null, input);
                fail(name + " must retain its runtime type check");
            } catch (InvocationTargetException expected) {
                assertTrue(expected.getCause() instanceof ClassCastException);
            }
        }
    }
}
