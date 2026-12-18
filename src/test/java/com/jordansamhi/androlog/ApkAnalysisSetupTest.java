package com.jordansamhi.androlog;

import org.junit.After;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.iface.MultiDexContainer;
import org.jf.dexlib2.iface.DexFile;
import org.jf.dexlib2.iface.instruction.Instruction;
import org.jf.dexlib2.iface.instruction.OneRegisterInstruction;
import org.jf.dexlib2.iface.instruction.TwoRegisterInstruction;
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
import soot.toDex.DexPrinter;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class ApkAnalysisSetupTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    @After public void resetScene() { G.reset(); }

    @Test public void normalizeNullReferenceCastButKeepPrimitiveCastsAndTags() {
        G.reset();
        Jimple j = Jimple.v();
        JimpleBody body = j.newBody();
        RefType string = RefType.v("java.lang.String");
        Local ref = j.newLocal("ref", string);
        Local number = j.newLocal("number", LongType.v());
        body.getLocals().add(ref);
        body.getLocals().add(number);
        for (boolean tagged : new boolean[]{true, false}) {
            AssignStmt assignment = j.newAssignStmt(ref, j.newCastExpr(IntConstant.v(0), string));
            if (tagged) assignment.addTag(new BytecodeOffsetTag(66));
            body.getUnits().add(assignment);
        }
        CastExpr primitive = j.newCastExpr(IntConstant.v(0), LongType.v());
        body.getUnits().add(j.newAssignStmt(number, primitive));
        CastExpr nonzero = j.newCastExpr(IntConstant.v(1), string);
        body.getUnits().add(j.newAssignStmt(ref, nonzero));
        ArrayType array = ArrayType.v(IntType.v(), 1);
        Local values = j.newLocal("values", array);
        body.getLocals().add(values);
        AssignStmt arrayCast = j.newAssignStmt(values, j.newCastExpr(IntConstant.v(0), array));
        body.getUnits().add(arrayCast);
        ApkAnalysisSetup.preserveInterfaceAssignments(body);
        for (Unit unit : new Unit[]{body.getUnits().getFirst(),
                body.getUnits().getSuccOf(body.getUnits().getFirst())}) {
            CastExpr cast = (CastExpr) ((AssignStmt) unit).getRightOp();
            assertEquals(string, cast.getCastType());
            assertSame(NullConstant.v(), cast.getOp());
        }
        BytecodeOffsetTag offset = (BytecodeOffsetTag) body.getUnits().getFirst().getTag(BytecodeOffsetTag.NAME);
        assertEquals(66, offset.getBytecodeOffset());
        assertSame(NullConstant.v(), ((CastExpr) arrayCast.getRightOp()).getOp());
        assertEquals(IntConstant.v(1), nonzero.getOp());
        assertEquals(IntConstant.v(0), primitive.getOp());
    }

    @Test public void dexCopiesTheCheckedNullAsAnObject() throws Exception {
        G.reset();
        Path output = temporary.newFolder("cast").toPath();
        Options.v().set_output_dir(output.toString());
        Options.v().set_allow_phantom_refs(true);
        SootClass object = new SootClass("java.lang.Object", Modifier.PUBLIC);
        SootClass fixture = new SootClass("example.NullCast", Modifier.PUBLIC);
        fixture.setSuperclass(object);
        Scene.v().addClass(object);
        Scene.v().addClass(fixture);
        fixture.setApplicationClass();
        RefType string = RefType.v("java.lang.String");
        SootMethod method = new SootMethod("value", Collections.emptyList(), string, Modifier.PUBLIC | Modifier.STATIC);
        fixture.addMethod(method);
        Jimple j = Jimple.v();
        JimpleBody body = j.newBody(method);
        method.setActiveBody(body);
        Local ref = j.newLocal("ref", string);
        body.getLocals().add(ref);
        AssignStmt cast = j.newAssignStmt(ref, j.newCastExpr(IntConstant.v(0), string));
        cast.addTag(new BytecodeOffsetTag(66));
        Collections.addAll(body.getUnits(), cast, j.newReturnStmt(ref));
        ApkAnalysisSetup.preserveInterfaceAssignments(body);

        DexPrinter printer = new DexPrinter();
        printer.add(fixture);
        printer.print();
        DexFile dex = DexFileFactory.loadDexFile(output.resolve("classes.dex").toFile(), Opcodes.forApi(26));
        Iterator<? extends Instruction> instructions = dex.getClasses().iterator().next().getMethods()
                .iterator().next().getImplementation().getInstructions().iterator();
        while (instructions.hasNext()) {
            Instruction check = instructions.next();
            if (check.getOpcode() != Opcode.CHECK_CAST) continue;
            Instruction copy = instructions.next();
            assertEquals(Opcode.MOVE_OBJECT, copy.getOpcode());
            assertEquals(((OneRegisterInstruction) check).getRegisterA(), ((TwoRegisterInstruction) copy).getRegisterB());
            return;
        }
        fail("Missing original check-cast");
    }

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
