package com.jordansamhi.androlog.instrumentation;

import com.jordansamhi.androspecter.files.LibrariesManager;
import com.jordansamhi.androlog.utils.PackageScope;
import com.jordansamhi.androspecter.utils.Constants;
import soot.Body;
import soot.BodyTransformer;
import soot.Local;
import soot.PackManager;
import soot.Scene;
import soot.SootClass;
import soot.SootMethodRef;
import soot.Transform;
import soot.Trap;
import soot.Unit;
import soot.dexpler.DalvikThrowAnalysis;
import soot.jimple.EnterMonitorStmt;
import soot.jimple.ExitMonitorStmt;
import soot.jimple.IdentityStmt;
import soot.jimple.Jimple;
import soot.jimple.MonitorStmt;
import soot.jimple.ReturnStmt;
import soot.jimple.ReturnVoidStmt;
import soot.jimple.Stmt;
import soot.jimple.StringConstant;
import soot.toolkits.graph.ExceptionalUnitGraph;
import soot.toolkits.scalar.InitAnalysis;
import soot.toolkits.scalar.SimpleLiveLocals;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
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
        boolean skipMonitors = Boolean.getBoolean(SKIP_MONITOR_STATEMENTS);
        if (skipMonitors || !body.getTraps().isEmpty()) {
            for (Unit unit : body.getUnits()) {
                if (!(unit instanceof MonitorStmt)) continue;
                if (skipMonitors) return statement -> false;
                Set<Unit> unsafe = unsafeProbes(body);
                return statement -> isEligible(statement) && !unsafe.contains(statement);
            }
        }
        return StatementInstrumenter::isEligible;
    }

    /**
     * A log call can throw even where a DEX move or branch cannot. Check the original
     * exception graph before inserting anything. A handler can read a local indirectly
     * through a jump, or by rethrowing into another protected range.
     */
    private static Set<Unit> unsafeProbes(Body body) {
        ExceptionalUnitGraph graph = new ExceptionalUnitGraph(body, DalvikThrowAnalysis.v(), false);
        InitAnalysis assigned = new InitAnalysis(graph);
        SimpleLiveLocals live = new SimpleLiveLocals(graph);
        Map<Unit, List<Unit>> held = monitorsBefore(body, graph);
        Set<Unit> unsafe = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Trap trap : body.getTraps()) {
            Unit handler = trap.getHandlerUnit();
            List<Local> required = live.getLiveLocalsBefore(handler);
            for (Unit u = trap.getBeginUnit(); u != trap.getEndUnit(); u = body.getUnits().getSuccOf(u)) {
                if (!isEligible((Stmt) u)) continue;
                // A move after a normal unlock can still lie inside the cleanup trap.
                // Even an assigned register does not mean that its lock is still held.
                List<Unit> locks = held.get(u);
                if (locks == null || locks == AMBIGUOUS || !locks.equals(held.get(handler))) {
                    unsafe.add(u);
                    continue;
                }
                for (Local local : required) {
                    if (!assigned.getFlowBefore(u).contains(local)) {
                        unsafe.add(u);
                        break;
                    }
                }
            }
        }
        return unsafe;
    }

    private static final List<Unit> AMBIGUOUS = Collections.singletonList(null);

    /** Track acquisition sites, not local names. DEX often copies the lock before releasing it. */
    private static Map<Unit, List<Unit>> monitorsBefore(Body body, ExceptionalUnitGraph graph) {
        Map<Unit, List<Unit>> before = new IdentityHashMap<>();
        Deque<Unit> work = new ArrayDeque<>();
        mergeLocks(body.getUnits().getFirst(), Collections.emptyList(), before, work);
        while (!work.isEmpty()) {
            Unit unit = work.removeFirst();
            List<Unit> in = before.get(unit);
            List<Unit> out = in;
            if (in != AMBIGUOUS) {
                if (unit instanceof EnterMonitorStmt) {
                    out = new ArrayList<>(in);
                    out.add(unit);
                } else if (unit instanceof ExitMonitorStmt) {
                    out = in.isEmpty() ? AMBIGUOUS : in.subList(0, in.size() - 1);
                }
            }
            for (Unit next : graph.getUnexceptionalSuccsOf(unit)) mergeLocks(next, out, before, work);
            // Soot's exceptional successors include predecessors of throwers. Only use
            // actual throw sites, with the state from before the operation completed.
            for (ExceptionalUnitGraph.ExceptionDest dest : graph.getExceptionDests(unit)) {
                if (dest.getTrap() != null) mergeLocks(dest.getHandlerNode(), in, before, work);
            }
        }
        return before;
    }

    private static void mergeLocks(Unit unit, List<Unit> incoming, Map<Unit, List<Unit>> before, Deque<Unit> work) {
        List<Unit> previous = before.get(unit);
        if (previous == AMBIGUOUS || incoming.equals(previous)) return;
        before.put(unit, previous == null ? incoming : AMBIGUOUS);
        work.addLast(unit);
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
