package com.jordansamhi.androlog.instrumentation;

import soot.Body;
import soot.Local;
import soot.Trap;
import soot.Unit;
import soot.dexpler.DalvikThrowAnalysis;
import soot.jimple.EnterMonitorStmt;
import soot.jimple.ExitMonitorStmt;
import soot.jimple.MonitorStmt;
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

/** Locations where adding a throwing instruction can invalidate a monitor cleanup path. */
final class MonitorProbeSafety {
    private MonitorProbeSafety() { }

    static boolean hasMonitor(Body body) {
        for (Unit unit : body.getUnits()) if (unit instanceof MonitorStmt) return true;
        return false;
    }

    /**
     * A log call can throw even where a DEX move or branch cannot. Check the original
     * exception graph before inserting anything. A handler can read a local indirectly
     * through a jump, or by rethrowing into another protected range.
     */
    static Set<Unit> unsafeBefore(Body body) {
        if (body.getTraps().isEmpty() || !hasMonitor(body)) return Collections.emptySet();
        ExceptionalUnitGraph graph = new ExceptionalUnitGraph(body, DalvikThrowAnalysis.v(), false);
        InitAnalysis assigned = new InitAnalysis(graph);
        SimpleLiveLocals live = new SimpleLiveLocals(graph);
        Map<Unit, List<Unit>> held = monitorsBefore(body, graph);
        Set<Unit> unsafe = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Trap trap : body.getTraps()) {
            Unit handler = trap.getHandlerUnit();
            List<Local> required = live.getLiveLocalsBefore(handler);
            for (Unit u = trap.getBeginUnit(); u != trap.getEndUnit(); u = body.getUnits().getSuccOf(u)) {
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

    /** Track acquisition sites because DEX often copies a lock to another local before releasing it. */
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
}
