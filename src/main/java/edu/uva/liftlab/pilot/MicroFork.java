package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;
import soot.toolkits.graph.ExceptionalUnitGraph;
import soot.toolkits.scalar.SimpleLiveLocals;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static edu.uva.liftlab.pilot.Code.J;

/**
 * Checkpoints for micro-forks (paper appendix B.1).
 *
 * The original brackets every call on the way to a wait of a service loop (see ServiceLoops) with
 * push and pop, which record the live locals. The pilot method starts with a jump table: if the thread is
 * being fast-forwarded, it restores the locals and jumps to the recorded call.
 */
final class MicroFork {
    private static final String CHECKPOINT = "org.pilot.concurrency.Checkpoint";
    private static final Type LOCALS = ArrayType.v(Code.OBJECT, 1);

    private final ServiceLoops loops;
    final List<String> skipped = new ArrayList<>();
    int sites;

    MicroFork(ServiceLoops loops) {
        this.loops = loops;
    }

    boolean appliesTo(SootMethod m) {
        return loops.sites.containsKey(m);
    }

    /** One call site in a method, in the original and in the pilot version. */
    static final class Site {
        final Unit unit;
        final List<Local> locals;
        /** Objects whose synchronized blocks enclose the call site, from the outermost to the innermost. */
        final List<Value> monitors;
        final int kind;
        final int idle;

        Site(Unit unit, List<Local> locals, List<Value> monitors, int kind, int idle) {
            this.unit = unit;
            this.locals = locals;
            this.monitors = monitors;
            this.kind = kind;
            this.idle = idle;
        }
    }

    /**
     * Compiled code allocates X before it evaluates the arguments of new X(...). A raw object cannot
     * be saved, so the allocation is moved to the constructor call, after the arguments.
     */
    static void sinkAllocations(Body b) {
        Map<Local, List<Unit>> definitions = new HashMap<>();
        Map<Local, List<Unit>> constructors = new HashMap<>();
        for (Unit u : b.getUnits()) {
            if (u instanceof DefinitionStmt && ((DefinitionStmt) u).getLeftOp() instanceof Local) {
                definitions.computeIfAbsent((Local) ((DefinitionStmt) u).getLeftOp(), k -> new ArrayList<>()).add(u);
            } else if (u instanceof InvokeStmt && ((InvokeStmt) u).getInvokeExpr() instanceof SpecialInvokeExpr) {
                SpecialInvokeExpr e = (SpecialInvokeExpr) ((InvokeStmt) u).getInvokeExpr();
                if (e.getMethodRef().name().equals("<init>")) {
                    constructors.computeIfAbsent((Local) e.getBase(), k -> new ArrayList<>()).add(u);
                }
            }
        }
        definitions.forEach((l, units) -> {
            Unit d = units.get(0);
            if (units.size() == 1 && d instanceof AssignStmt && ((AssignStmt) d).getRightOp() instanceof NewExpr
                    && constructors.containsKey(l)) {
                for (Unit init : constructors.get(l)) {
                    b.getUnits().insertBefore((Unit) d.clone(), init);
                }
                b.getUnits().remove(d);
            }
        });
    }

    /** Call sites with the locals to save, in the order of the jump table. */
    List<Site> sitesOf(SootMethod m, Body b) {
        List<Site> result = new ArrayList<>();
        Map<Unit, ServiceLoops.Kind> units = loops.sites.get(m);
        ExceptionalUnitGraph graph = new ExceptionalUnitGraph(b);
        SimpleLiveLocals live = new SimpleLiveLocals(graph);
        Map<Unit, List<Value>> monitors = heldMonitors(graph);
        for (Unit u : b.getUnits()) {
            if (!units.containsKey(u)) {
                continue;
            }
            Set<Local> alive = new LinkedHashSet<>(live.getLiveLocalsBefore(u));
            // In x = call(), the old value of x is still live if the call throws and a handler reads it.
            graph.getExceptionalSuccsOf(u).forEach(h -> alive.addAll(live.getLiveLocalsBefore(h)));
            List<Local> locals = new ArrayList<>(alive);
            if (!m.isStatic()) {
                locals.remove(b.getThisLocal());
            }
            if (holdsUninitialized(b, u, locals)) {
                skipped.add(m + ": " + u);
            } else {
                result.add(new Site(u, locals, monitors.getOrDefault(u, new ArrayList<>()),
                        units.get(u).ordinal() + (loops.isRoot(m) ? ServiceLoops.Kind.ROOT : 0),
                        loops.idle(m, u).ordinal()));
            }
        }
        return result;
    }

    /** The monitors held at each unit. The JVM requires that all paths to a unit agree on them. */
    private static Map<Unit, List<Value>> heldMonitors(ExceptionalUnitGraph graph) {
        Map<Unit, List<Value>> held = new HashMap<>();
        Deque<Unit> work = new ArrayDeque<>(graph.getHeads());
        work.forEach(u -> held.put(u, new ArrayList<>()));
        while (!work.isEmpty()) {
            Unit u = work.poll();
            List<Value> after = new ArrayList<>(held.get(u));
            if (u instanceof EnterMonitorStmt) {
                after.add(((EnterMonitorStmt) u).getOp());
            } else if (u instanceof ExitMonitorStmt && !after.isEmpty()) {
                after.remove(after.size() - 1);
            }
            for (Unit next : graph.getUnexceptionalSuccsOf(u)) {
                if (held.putIfAbsent(next, after) == null) {
                    work.add(next);
                }
            }
            for (Unit handler : graph.getExceptionalSuccsOf(u)) {
                if (held.putIfAbsent(handler, held.get(u)) == null) {
                    work.add(handler);
                }
            }
        }
        return held;
    }

    /** new X(...) with a blocking call among the arguments: the raw object cannot be saved. */
    private static boolean holdsUninitialized(Body b, Unit site, List<Local> locals) {
        Set<Local> raw = new LinkedHashSet<>();
        for (Unit u : b.getUnits()) {
            if (u == site) {
                raw.retainAll(locals);
                return !raw.isEmpty();
            }
            if (u instanceof AssignStmt && ((AssignStmt) u).getRightOp() instanceof NewExpr) {
                raw.add((Local) ((AssignStmt) u).getLeftOp());
            } else if (u instanceof InvokeStmt && ((InvokeStmt) u).getInvokeExpr() instanceof SpecialInvokeExpr) {
                raw.remove((Local) ((SpecialInvokeExpr) ((InvokeStmt) u).getInvokeExpr()).getBase());
            }
        }
        return false;
    }

    static String signature(SootMethod twin) {
        return signature(twin, twin.getName());
    }

    /** Name and descriptor of a method with the parameters of m. */
    static String signature(SootMethod m, String name) {
        StringBuilder s = new StringBuilder(name).append('(');
        for (Type t : m.getParameterTypes()) {
            s.append(AbstractJasminClass.jasminDescriptorOf(t));
        }
        return s.append(')').append(AbstractJasminClass.jasminDescriptorOf(m.getReturnType())).toString();
    }

    /** Runs enter before a unit, and exit after it however it ends. */
    private static void bracket(Body b, Unit site, List<Unit> enter, Supplier<Unit> exit) {
        b.getUnits().insertBefore(enter, site);
        Unit next = b.getUnits().getSuccOf(site);
        Local t = Code.local(b, "t", Code.THROWABLE);
        Unit end = exit.get();
        Unit handler = J.newIdentityStmt(t, J.newCaughtExceptionRef());
        b.getUnits().insertAfter(Code.listOf(end, J.newGotoStmt(next), handler, exit.get(), J.newThrowStmt(t)), site);
        b.getTraps().addFirst(J.newTrap(Code.THROWABLE.getSootClass(), site, end, handler));
    }

    private static Value owner(SootMethod twin) {
        return ClassConstant.fromType(twin.getDeclaringClass().getType());
    }

    void instrumentOriginal(Body b, SootMethod twin, List<Site> sitesOfBody) {
        int k = 0;
        for (Site s : sitesOfBody) {
            List<Unit> push = new ArrayList<>();
            Local saved = Code.local(b, "saved", LOCALS);
            push.add(J.newAssignStmt(saved, J.newNewArrayExpr(Code.OBJECT, IntConstant.v(s.locals.size()))));
            for (int i = 0; i < s.locals.size(); i++) {
                Local l = s.locals.get(i);
                Value v = l;
                if (l.getType() instanceof PrimType) {
                    Local boxed = Code.local(b, "boxed", ((PrimType) l.getType()).boxedType());
                    push.add(J.newAssignStmt(boxed, box(l)));
                    v = boxed;
                }
                push.add(J.newAssignStmt(J.newArrayRef(saved, IntConstant.v(i)), v));
            }
            push.add(Code.invoke(Code.call(CHECKPOINT, "push", owner(twin), StringConstant.v(signature(twin)),
                    b.getMethod().isStatic() ? NullConstant.v() : b.getThisLocal(), IntConstant.v(k++),
                    IntConstant.v(s.kind), saved)));
            bracket(b, s.unit, push, () -> Code.invoke(Code.call(CHECKPOINT, "pop")));
            sites++;
        }
    }

    /** @param sitesOfTwin the sites of the original, translated to the body of the pilot method */
    void instrumentTwin(Body b, List<Site> sitesOfTwin) {
        Local saved = Code.local(b, "saved", LOCALS);
        Local site = Code.local(b, "site", IntType.v());
        Unit begin = J.newNopStmt();
        List<Unit> targets = new ArrayList<>();
        for (Site s : sitesOfTwin) {
            Local before = Code.local(b, "idle", IntType.v());
            Unit enter = J.newAssignStmt(before, Code.call(CHECKPOINT, "enter", owner(b.getMethod()),
                    StringConstant.v(signature(b.getMethod())), IntConstant.v(s.idle)));
            bracket(b, s.unit, Code.listOf(enter), () -> Code.invoke(Code.call(CHECKPOINT, "leave", before)));

            List<Unit> restore = new ArrayList<>();
            restore.add(J.newNopStmt());
            for (int i = 0; i < s.locals.size(); i++) {
                Local l = s.locals.get(i);
                if (l.getType() instanceof NullType) {
                    restore.add(J.newAssignStmt(l, NullConstant.v()));
                    continue;
                }
                Local o = Code.local(b, "o", Code.OBJECT);
                restore.add(J.newAssignStmt(o, J.newArrayRef(saved, IntConstant.v(i))));
                if (l.getType() instanceof PrimType) {
                    RefType boxedType = ((PrimType) l.getType()).boxedType();
                    Local boxed = Code.local(b, "boxed", boxedType);
                    restore.add(J.newAssignStmt(boxed, J.newCastExpr(o, boxedType)));
                    restore.add(J.newAssignStmt(l, J.newVirtualInvokeExpr(boxed, Scene.v().makeMethodRef(
                            boxedType.getSootClass(), l.getType() + "Value", new ArrayList<>(), l.getType(), false))));
                } else {
                    restore.add(J.newAssignStmt(l, J.newCastExpr(o, l.getType())));
                }
            }
            s.monitors.forEach(v -> restore.add(
                    Code.invoke(Code.call("org.pilot.concurrency.LockManager", "phantomEnter", v))));
            restore.add(J.newGotoStmt(enter));
            restore.forEach(b.getUnits()::add);
            targets.add(restore.get(0));
        }
        List<Unit> enter = new ArrayList<>();
        enter.add(J.newAssignStmt(saved, Code.call(CHECKPOINT, "resume",
                owner(b.getMethod()), StringConstant.v(signature(b.getMethod())))));
        enter.add(J.newIfStmt(J.newEqExpr(saved, NullConstant.v()), begin));
        enter.add(J.newAssignStmt(site, Code.call(CHECKPOINT, "resumeCallSite")));
        enter.add(J.newTableSwitchStmt(site, 0, targets.size() - 1, targets, begin));
        enter.add(begin);
        Code.prologue(b, enter);
    }

    private static Value box(Local l) {
        PrimType t = (PrimType) l.getType();
        return J.newStaticInvokeExpr(Scene.v().makeMethodRef(t.boxedType().getSootClass(), "valueOf",
                Code.listOf((Type) t), t.boxedType(), true), l);
    }

    /** Sites of a body, for the same body after cloning. */
    static List<Site> translate(List<Site> sites, Body from, Body to) {
        Map<Unit, Unit> units = new HashMap<>();
        Iterator<Unit> i = to.getUnits().iterator();
        for (Unit u : from.getUnits()) {
            units.put(u, i.next());
        }
        Map<Local, Local> locals = new HashMap<>();
        Iterator<Local> j = to.getLocals().iterator();
        for (Local l : from.getLocals()) {
            locals.put(l, j.next());
        }
        List<Site> result = new ArrayList<>();
        for (Site s : sites) {
            List<Local> translated = new ArrayList<>();
            s.locals.forEach(l -> translated.add(locals.get(l)));
            List<Value> monitors = new ArrayList<>();
            s.monitors.forEach(v -> monitors.add(v instanceof Local ? locals.get(v) : v));
            result.add(new Site(units.get(s.unit), translated, monitors, s.kind, s.idle));
        }
        return result;
    }
}
