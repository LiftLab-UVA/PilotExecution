package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;
import soot.toolkits.graph.ExceptionalUnitGraph;
import soot.toolkits.graph.StronglyConnectedComponentsFast;

import java.util.*;

/**
 * Finds the service threads on which a pilot run may have an effect without calling them (paper
 * appendix B.1 and B.3): threads with a loop that waits for work, or that polls shared variables.
 *
 * The roots are the bodies of threads and tasks: run(), call(), and lambdas used as such. A service
 * loop is a loop, at most DEPTH calls below a root, that contains a wait, at most DEPTH calls below
 * the loop. All methods on the path from the root to the wait get checkpoints. Threads that serve
 * client requests are not among the roots and are never forked, because their response cannot be
 * isolated.
 */
final class ServiceLoops {
    private static final int DEPTH = 3;
    private static final String RUN_BODY = "run$body";
    /** Calls with more possible targets are not followed. They are extension points and not part of a loop. */
    private static final int MAX_TARGETS = 4;

    /** Kinds of call sites, with the same numbers as in the runtime. */
    enum Kind {
        /** Of a method with checkpoints. */
        CALL,
        /** Until another thread signals. */
        SIGNAL,
        /** Until another thread signals or the time is up. */
        TIMED,
        SLEEP;

        static final int ROOT = 4;
    }

    /** How idle a phantom thread is while it waits at a site; see Checkpoint in the runtime. */
    enum Idle {BUSY, LATER, WAIT, NOW}

    /** A loop whose next step depends on a field. */
    static final class Reader {
        final SootMethod loop;
        /** Fields that lead from "this" of the loop to the owner; null if static or unknown. */
        final List<SootField> path;

        Reader(SootMethod loop, List<SootField> path) {
            this.loop = loop;
            this.path = path;
        }
    }

    private final Map<String, SootMethod> bodies = new HashMap<>();
    private final Map<String, List<SootMethod>> bySignature = new HashMap<>();
    private final Map<SootMethod, Map<Unit, Kind>> waits = new HashMap<>();
    private final Map<SootMethod, Map<Unit, List<SootMethod>>> calls = new HashMap<>();
    private final Map<SootMethod, Set<Unit>> inLoop = new HashMap<>();
    private final Set<SootMethod> roots = new LinkedHashSet<>();
    /** Methods that wait, and how many calls away the wait is. */
    private final Map<SootMethod, Integer> distance = new HashMap<>();
    private final Config config;

    /** Methods with checkpoints, with the units in each that lead to a wait. */
    final Map<SootMethod, Map<Unit, Kind>> sites = new LinkedHashMap<>();
    /** Loop methods with the roots that reach them. */
    final Map<SootMethod, Set<SootMethod>> loops = new LinkedHashMap<>();
    final Map<SootField, List<Reader>> readers = new LinkedHashMap<>();
    /** Loops that read a collection or atomic variable through a local variable. */
    final Set<SootMethod> localReaders = new LinkedHashSet<>();

    /** All methods; a thread is often created in a constructor, which itself has no checkpoints. */
    private final Collection<SootMethod> all;

    /** @param methods those that can have checkpoints */
    ServiceLoops(Config config, Collection<SootMethod> methods, Collection<SootMethod> all) {
        this.config = config;
        this.all = all;
        for (SootMethod m : methods) {
            bodies.put(m.getSignature(), m);
            bySignature.computeIfAbsent(m.getSubSignature(), k -> new ArrayList<>()).add(m);
        }
    }

    // ---- waits ----

    static Kind waitAt(Stmt s) {
        if (!s.containsInvokeExpr() || s.getInvokeExpr() instanceof DynamicInvokeExpr) {
            return null;
        }
        SootMethodRef m = s.getInvokeExpr().getMethodRef();
        String owner = m.declaringClass().getName();
        int args = m.parameterTypes().size();
        switch (owner) {
            case "org.pilot.concurrency.LockManager":
                return !m.name().equals("wait") ? null : args == 1 ? Kind.SIGNAL : Kind.TIMED;
            case "org.pilot.hooks.PilotQueues":
                return m.name().equals("take") ? Kind.SIGNAL
                        : m.name().equals("poll") && args > 1 ? Kind.TIMED : null;
            case "org.pilot.hooks.PilotExecutors":
                return m.name().equals("join") || m.name().equals("get") && args == 1 ? Kind.SIGNAL
                        : m.name().equals("get") ? Kind.TIMED : null;
            case "org.pilot.hooks.PilotThreads":
                return m.name().equals("sleep") ? Kind.SLEEP : m.name().equals("park") ? Kind.SIGNAL
                        : m.name().startsWith("park") ? Kind.TIMED : null;
            default:
        }
        if (m.name().startsWith("await") && (Code.isSubtype(owner, "java.util.concurrent.locks.Condition")
                || Code.isSubtype(owner, "java.util.concurrent.CountDownLatch"))) {
            return args == 0 ? Kind.SIGNAL : Kind.TIMED;
        }
        if (m.name().startsWith("acquire") && Code.isSubtype(owner, "java.util.concurrent.Semaphore")) {
            return Kind.SIGNAL;
        }
        return null;
    }

    // ---- call graph ----

    private List<SootMethod> targets(InvokeExpr e) {
        SootMethodRef r = e.getMethodRef();
        String owner = r.declaringClass().getName();
        if (e instanceof StaticInvokeExpr || e instanceof SpecialInvokeExpr) {
            for (SootClass c = r.declaringClass(); c != null; c = c.hasSuperclass() ? c.getSuperclass() : null) {
                SootMethod m = bodies.get("<" + c.getName() + ": " + r.getSubSignature() + ">");
                if (m != null) {
                    return Collections.singletonList(m);
                }
            }
            return Collections.emptyList();
        }
        List<SootMethod> found = new ArrayList<>();
        for (SootMethod m : bySignature.getOrDefault(r.getSubSignature().toString(), Collections.emptyList())) {
            String cls = m.getDeclaringClass().getName();
            if (!m.isStatic() && (Code.isSubtype(cls, owner) || Code.isSubtype(owner, cls))) {
                found.add(m);
                if (found.size() > MAX_TARGETS) {
                    return Collections.emptyList();
                }
            }
        }
        return found;
    }

    private void scan(SootMethod m) {
        Map<Unit, Kind> w = new LinkedHashMap<>();
        Map<Unit, List<SootMethod>> c = new LinkedHashMap<>();
        for (Unit u : m.getActiveBody().getUnits()) {
            Stmt s = (Stmt) u;
            Kind kind = waitAt(s);
            if (kind != null) {
                w.put(u, kind);
            } else if (s.containsInvokeExpr() && !(s.getInvokeExpr() instanceof DynamicInvokeExpr)
                    && !s.getInvokeExpr().getMethodRef().name().equals("<init>")) {
                List<SootMethod> t = targets(s.getInvokeExpr());
                if (!t.isEmpty()) {
                    c.put(u, t);
                }
            }
        }
        waits.put(m, w);
        calls.put(m, c);
    }

    private Set<Unit> unitsInLoops(SootMethod m) {
        return inLoop.computeIfAbsent(m, k -> {
            Set<Unit> units = new HashSet<>();
            for (List<Unit> scc : new StronglyConnectedComponentsFast<>(
                    new ExceptionalUnitGraph(m.getActiveBody())).getTrueComponents()) {
                units.addAll(scc);
            }
            return units;
        });
    }

    private void findRoots() {
        for (SootMethod m : bodies.values()) {
            String cls = m.getDeclaringClass().getName();
            if (!m.isStatic() && m.getParameterCount() == 0 && !m.getDeclaringClass().isInterface()
                    && (m.getName().equals("run") && !m.getDeclaringClass().declaresMethodByName(RUN_BODY) && Code.isSubtype(cls, "java.lang.Runnable")
                    || m.getName().equals("call") && Code.isSubtype(cls, "java.util.concurrent.Callable"))) {
                roots.add(m);
            } else if (m.getName().equals(RUN_BODY)) {
                roots.add(m); // of a thread; its run() only enters the run
            }
        }
        for (SootMethod m : all) {
            for (Unit u : m.getActiveBody().getUnits()) {
                if (((Stmt) u).containsInvokeExpr() && ((Stmt) u).getInvokeExpr() instanceof DynamicInvokeExpr) {
                    DynamicInvokeExpr e = (DynamicInvokeExpr) ((Stmt) u).getInvokeExpr();
                    String type = e.getMethodRef().returnType().toString();
                    if (type.equals("java.lang.Runnable") || type.equals("java.util.concurrent.Callable")) {
                        for (Value a : e.getBootstrapArgs()) {
                            if (a instanceof MethodHandle && ((MethodHandle) a).isMethodRef()) {
                                SootMethod t = bodies.get(((MethodHandle) a).getMethodRef().getSignature());
                                if (t != null) {
                                    roots.add(t);
                                }
                            }
                        }
                    }
                }
            }
        }
        roots.removeIf(m -> Config.matches(config.microForkExclude, m.getDeclaringClass().getName()));
    }

    // ---- analysis ----

    void analyze() {
        bodies.values().forEach(this::scan);
        // Number of calls to the next wait. A loop that sleeps is a polling loop itself, and is not a wait
        // for its callers.
        waits.forEach((m, w) -> {
            for (Map.Entry<Unit, Kind> e : w.entrySet()) {
                if (e.getValue() != Kind.SLEEP || !unitsInLoops(m).contains(e.getKey())) {
                    distance.put(m, 0);
                }
            }
        });
        for (int d = 1; d < DEPTH; d++) {
            for (Map.Entry<SootMethod, Map<Unit, List<SootMethod>>> e : calls.entrySet()) {
                if (!distance.containsKey(e.getKey())) {
                    for (List<SootMethod> targets : e.getValue().values()) {
                        for (SootMethod t : targets) {
                            if (distance.getOrDefault(t, DEPTH) == d - 1) {
                                distance.putIfAbsent(e.getKey(), d);
                            }
                        }
                    }
                }
            }
        }
        Map<SootMethod, Map<Unit, Kind>> candidates = new HashMap<>();
        for (SootMethod m : bodies.values()) {
            Map<Unit, Kind> here = waitsInLoop(m);
            if (!here.isEmpty()) {
                candidates.put(m, here);
            }
        }
        findRoots();
        for (SootMethod root : roots) {
            follow(root, 0, new ArrayDeque<>(), candidates);
        }
    }

    boolean isRoot(SootMethod m) {
        return roots.contains(m);
    }

    Idle idle(SootMethod m, Unit u) {
        boolean loop = loops.containsKey(m) && unitsInLoops(m).contains(u);
        if (waits.get(m).containsKey(u)) {
            return loop && isRoot(m) ? Idle.NOW : Idle.WAIT;
        }
        return loop && calls.get(m).get(u).stream().anyMatch(t -> distance.getOrDefault(t, DEPTH) == 0)
                ? Idle.LATER : Idle.BUSY;
    }

    private Map<Unit, Kind> waitsInLoop(SootMethod m) {
        Map<Unit, Kind> here = new LinkedHashMap<>();
        waits.get(m).forEach((u, w) -> {
            if (unitsInLoops(m).contains(u)) {
                here.put(u, w);
            }
        });
        calls.get(m).forEach((u, targets) -> {
            if (targets.stream().anyMatch(distance::containsKey) && unitsInLoops(m).contains(u)) {
                here.put(u, Kind.CALL);
            }
        });
        if (!here.isEmpty() && here.values().stream().allMatch(w -> w == Kind.SLEEP)
                && polledFields(m).isEmpty() && !pollsLocal(m)) {
            here.clear(); // a pause between attempts, on which other threads have no effect
        }
        return here;
    }

    /** Depth first search from a root. path holds the methods above m with the unit that calls the next one. */
    private void follow(SootMethod m, int depth, Deque<Map.Entry<SootMethod, Unit>> path,
                        Map<SootMethod, Map<Unit, Kind>> candidates) {
        Map<Unit, Kind> loop = candidates.get(m);
        if (loop != null) {
            SootMethod root = path.isEmpty() ? m : path.peekFirst().getKey();
            boolean first = loops.computeIfAbsent(m, k -> new LinkedHashSet<>()).add(root);
            for (Map.Entry<SootMethod, Unit> e : path) {
                sites.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).put(e.getValue(), Kind.CALL);
            }
            if (first) {
                markDown(m, loop);
                polledFields(m).forEach((f, r) -> readers.computeIfAbsent(f, k -> new ArrayList<>()).addAll(r));
                if (pollsLocal(m)) {
                    localReaders.add(m);
                }
            }
        }
        if (depth >= DEPTH) {
            return;
        }
        calls.get(m).forEach((u, targets) -> {
            for (SootMethod t : targets) {
                if (t != m && path.stream().noneMatch(e -> e.getKey() == t)) {
                    path.addLast(new AbstractMap.SimpleEntry<>(m, u));
                    follow(t, (t.getModifiers() & Code.SYNTHETIC) != 0 ? depth : depth + 1, path, candidates);
                    path.removeLast();
                }
            }
        });
    }

    private void markDown(SootMethod m, Map<Unit, Kind> units) {
        Map<Unit, Kind> mine = sites.computeIfAbsent(m, k -> new LinkedHashMap<>());
        units.forEach((u, w) -> {
            mine.put(u, w);
            if (w == Kind.CALL) {
                for (SootMethod t : calls.get(m).get(u)) {
                    if (distance.containsKey(t) && !(sites.containsKey(t) && t == m)) {
                        Map<Unit, Kind> below = new LinkedHashMap<>(waits.get(t));
                        calls.get(t).forEach((v, next) -> {
                            if (next.stream().anyMatch(n -> distance.getOrDefault(n, DEPTH) < distance.get(t))) {
                                below.put(v, Kind.CALL);
                            }
                        });
                        if (!sites.getOrDefault(t, Collections.emptyMap()).keySet().containsAll(below.keySet())) {
                            markDown(t, below);
                        }
                    }
                }
            }
        });
    }

    // ---- shared variables ----

    private static boolean shared(SootField f) {
        return !f.isFinal() || f.getType() instanceof ArrayType || f.getType() instanceof RefType
                && ((RefType) f.getType()).getClassName().startsWith("java.util.");
    }

    /** Whether objects of a type hold values that other threads can wait for. */
    static boolean isContainer(Type t) {
        String name = t instanceof RefType ? ((RefType) t).getClassName() : "";
        return name.startsWith("java.util.concurrent.atomic.") || name.startsWith("java.util.")
                && (Code.isSubtype(name, "java.util.Collection") || Code.isSubtype(name, "java.util.Map"));
    }

    /** Local variables on whose values the branches in a loop depend. */
    private static Set<Local> relevant(Set<Unit> loop) {
        Set<Local> relevant = new HashSet<>();
        for (boolean grew = true; grew; ) {
            grew = false;
            for (Unit u : loop) {
                if (u instanceof IfStmt || u instanceof SwitchStmt
                        || u instanceof DefinitionStmt && relevant.contains(((DefinitionStmt) u).getLeftOp())) {
                    for (ValueBox v : u.getUseBoxes()) {
                        grew |= v.getValue() instanceof Local && relevant.add((Local) v.getValue());
                    }
                }
            }
        }
        return relevant;
    }

    /** Whether a branch in a loop of m depends on a container that was created before the loop. */
    private boolean pollsLocal(SootMethod m) {
        Set<Unit> loop = unitsInLoops(m);
        Set<Local> relevant = relevant(loop);
        for (Unit u : loop) {
            if (u instanceof AssignStmt && relevant.contains(((AssignStmt) u).getLeftOp())
                    && ((AssignStmt) u).containsInvokeExpr()) {
                Value asked = Code.receiver(((AssignStmt) u).getInvokeExpr());
                if (asked instanceof Local && isContainer(asked.getType()) && loop.stream().noneMatch(
                        d -> d instanceof DefinitionStmt && ((DefinitionStmt) d).getLeftOp().equals(asked))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Fields read in a loop of m, directly or by a method like isClosed(), on which a branch depends. */
    private Map<SootField, List<Reader>> polledFields(SootMethod m) {
        Map<SootField, List<Reader>> found = new LinkedHashMap<>();
        Body b = m.getActiveBody();
        Set<Unit> loop = unitsInLoops(m);
        Map<Local, List<Value>> definitions = definitions(b);
        Set<Local> relevant = relevant(loop);
        for (Unit u : loop) {
            if (!(u instanceof AssignStmt) || !relevant.contains(((AssignStmt) u).getLeftOp())) {
                continue;
            }
            Value v = ((AssignStmt) u).getRightOp();
            if (v instanceof FieldRef) {
                add(found, m, ((FieldRef) v).getFieldRef().resolve(),
                        v instanceof InstanceFieldRef ? path(b, definitions, ((InstanceFieldRef) v).getBase()) : null);
            } else if (v instanceof InvokeExpr && calls.get(m).containsKey(u) && v instanceof InstanceInvokeExpr) {
                List<SootField> to = path(b, definitions, ((InstanceInvokeExpr) v).getBase());
                for (SootMethod t : calls.get(m).get(u)) {
                    if (t.getActiveBody().getUnits().size() > 25 || t.isStatic()) {
                        continue; // a call that does more than read the state
                    }
                    Map<Local, List<Value>> inner = definitions(t.getActiveBody());
                    for (Unit w : t.getActiveBody().getUnits()) {
                        if (w instanceof AssignStmt && ((AssignStmt) w).getRightOp() instanceof FieldRef) {
                            FieldRef r = (FieldRef) ((AssignStmt) w).getRightOp();
                            List<SootField> p = r instanceof InstanceFieldRef
                                    ? path(t.getActiveBody(), inner, ((InstanceFieldRef) r).getBase()) : null;
                            if (p != null && to != null) {
                                p = new ArrayList<>(p);
                                p.addAll(0, to);
                            } else {
                                p = null;
                            }
                            add(found, m, r.getFieldRef().resolve(), p);
                        }
                    }
                }
            }
        }
        return found;
    }

    private void add(Map<SootField, List<Reader>> found, SootMethod m, SootField f, List<SootField> path) {
        // If the owner cannot be determined, every thread in the loop may read the variable. This is only
        // assumed for variables that are meant for communication between threads.
        if (f != null && shared(f) && config.instruments(f.getDeclaringClass().getName())
                && (f.isStatic() || path != null || Modifier.isVolatile(f.getModifiers()))) {
            found.computeIfAbsent(f, k -> new ArrayList<>()).add(new Reader(m, path));
        }
    }

    private static Map<Local, List<Value>> definitions(Body b) {
        Map<Local, List<Value>> d = new HashMap<>();
        for (Unit u : b.getUnits()) {
            if (u instanceof DefinitionStmt && ((DefinitionStmt) u).getLeftOp() instanceof Local) {
                d.computeIfAbsent((Local) ((DefinitionStmt) u).getLeftOp(), k -> new ArrayList<>())
                        .add(((DefinitionStmt) u).getRightOp());
            }
        }
        return d;
    }

    /** this.a.b as [a, b]; null if the value has another origin. */
    private static List<SootField> path(Body b, Map<Local, List<Value>> definitions, Value v) {
        LinkedList<SootField> path = new LinkedList<>();
        for (int i = 0; i < 6 && v instanceof Local; i++) {
            if (!b.getMethod().isStatic() && v.equals(b.getThisLocal())) {
                return path;
            }
            List<Value> d = definitions.getOrDefault(v, Collections.emptyList());
            if (d.size() != 1) {
                return null;
            }
            v = d.get(0) instanceof CastExpr ? ((CastExpr) d.get(0)).getOp() : d.get(0);
            if (v instanceof InstanceFieldRef) {
                SootField f = ((InstanceFieldRef) v).getFieldRef().resolve();
                if (f == null) {
                    return null;
                }
                path.addFirst(f);
                v = ((InstanceFieldRef) v).getBase();
            }
        }
        return null;
    }
}
