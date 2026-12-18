package com.jordansamhi.androlog.instrumentation;

import com.jordansamhi.androspecter.files.LibrariesManager;
import com.jordansamhi.androlog.utils.PackageScope;
import com.jordansamhi.androspecter.utils.Constants;
import soot.Body;
import soot.BodyTransformer;
import soot.PackManager;
import soot.Scene;
import soot.SootClass;
import soot.SootMethodRef;
import soot.Transform;
import soot.Unit;
import soot.jimple.IdentityStmt;
import soot.jimple.Jimple;
import soot.jimple.MonitorStmt;
import soot.jimple.ReturnStmt;
import soot.jimple.ReturnVoidStmt;
import soot.jimple.Stmt;
import soot.jimple.StringConstant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/** Records arrival at a statement, including branches and operations that subsequently throw. */
public final class StatementInstrumenter {
    public static final String SKIP_MONITOR_STATEMENTS = "androlog.skipMonitorStatements";
    private final String tag;
    private final boolean includeLibraries;
    private final String targetPackage;
    private final SootMethodRef logger;
    private final LongAdder excludedProbes = new LongAdder();
    private final LongAdder affectedMethods = new LongAdder();

    /** AndroSpecter's Logger must have initialized its helper before constructing this transform. */
    public StatementInstrumenter(String tag, boolean includeLibraries, String targetPackage) {
        this.tag = tag;
        this.includeLibraries = includeLibraries;
        this.targetPackage = PackageScope.normalize(targetPackage);
        this.logger = Scene.v().getSootClass(Constants.LOG_CHECKER_CLASS).getMethod(Constants.SUB_SIG_LOG).makeRef();
    }

    /** Register after callsite capture, but before the other coverage transforms alter the body. */
    public void register() {
        PackManager.v().getPack("jtp").add(new Transform("jtp.andrologStatements", new BodyTransformer() {
            @Override protected void internalTransform(Body body, String phase, Map<String, String> options) {
                instrument(body);
            }
        }));
    }

    /** Shared with baseline collection: retain the existing statement IDs and exclusions. */
    public static boolean isEligible(Stmt statement) {
        return !(statement instanceof IdentityStmt || statement instanceof ReturnStmt
                || statement instanceof ReturnVoidStmt || statement instanceof MonitorStmt);
    }

    public long excludedProbeCount() { return excludedProbes.sum(); }
    public long affectedMethodCount() { return affectedMethods.sum(); }

    /** Compute the same selection on the original body for insertion, totals and code listings. */
    public static Predicate<Stmt> eligibleStatements(Body body) {
        if (Boolean.getBoolean(SKIP_MONITOR_STATEMENTS) && MonitorProbeSafety.hasMonitor(body)) {
            return statement -> false;
        }
        Set<Unit> unsafe = MonitorProbeSafety.unsafeBefore(body);
        return statement -> isEligible(statement) && !unsafe.contains(statement);
    }

    void instrument(Body body) {
        SootClass owner = body.getMethod().getDeclaringClass();
        String name = owner.getName();
        if (!body.getMethod().isConcrete() || name.equals(Constants.LOG_CHECKER_CLASS)
                || name.equals(MethodCallInstrumenter.RUNTIME_CLASS)
                || name.startsWith(MethodCallInstrumenter.RUNTIME_CLASS + "$")
                || name.equals(CustomLogInstrumenter.RUNTIME_CLASS)
                || !PackageScope.includes(targetPackage, owner.getPackageName())
                || (!includeLibraries && LibrariesManager.v().isLibrary(owner))) return;

        Predicate<Stmt> eligible = eligibleStatements(body);
        List<Unit> originals = new ArrayList<>();
        List<String> messages = new ArrayList<>();
        int index = 0, excluded = 0;
        for (Unit unit : body.getUnits()) {
            index++;
            if (!eligible.test((Stmt) unit)) {
                if (isEligible((Stmt) unit)) excluded++;
                continue;
            }
            originals.add(unit);
            // Capture every message before redirecting jumps: their textual targets must stay original.
            messages.add("STATEMENT=" + body.getMethod().getSignature() + "|" + unit + "|" + index);
        }
        if (excluded > 0) {
            excludedProbes.add(excluded);
            affectedMethods.increment();
        }
        if (originals.isEmpty()) return;
        for (int i = 0; i < originals.size(); i++) {
            Unit probe = Jimple.v().newInvokeStmt(Jimple.v().newStaticInvokeExpr(logger,
                    StringConstant.v(messages.get(i)), StringConstant.v(tag)));
            // Redirect incoming branches and trap boundaries with the original statement. Caught-exception
            // identities stay first in handlers, and constructor probes never access uninitialized this.
            body.getUnits().insertBefore(probe, originals.get(i));
        }
        body.validate();
    }
}
