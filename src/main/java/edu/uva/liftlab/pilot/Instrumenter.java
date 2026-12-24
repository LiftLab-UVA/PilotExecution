package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static edu.uva.liftlab.pilot.Code.J;

/**
 * Generates the pilot version of every method that touches isolated state or locks (paper 4.2):
 *
 * <pre>
 * T m(args) {
 *     if (PilotUtil.isDryRun()) return m$pilot(args);
 *     ... original ...
 * }
 * private T m$pilot(args) { ... uses shadow fields and speculative locks ... }
 * </pre>
 *
 * Callers are not changed: virtual dispatch selects the method as usual, and its first statement
 * the mode. Constructors, class initializers and interface methods have one body for both modes.
 */
final class Instrumenter {
    static final String PILOT = "$pilot";
    private static final String UTIL = "org.pilot.PilotUtil";
    private static final String LOCKS = "org.pilot.concurrency.LockManager";
    private static final String THREADS = "org.pilot.hooks.PilotThreads";
    private static final String HTTP = "org.pilot.hooks.PilotHttp";
    private static final String FAULTS = "org.pilot.hooks.PilotFaults";
    private static final RefType HTTP_TYPE = RefType.v(HTTP);

    private final Config config;
    private final Collection<SootClass> classes;
    final CallRewriter calls;
    ServiceLoops loops;
    MicroFork microFork;
    SharedVariables shared;
    private final Reuse reuse;
    ShadowFields fields;
    int twins;

    Instrumenter(Config config, Collection<SootClass> classes) {
        this.config = config;
        this.classes = classes;
        this.calls = new CallRewriter(config);
        this.reuse = new Reuse(config);
    }

    void run() {
        List<SootMethod> methods = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (SootClass c : classes) {
            names.add(c.getName());
            for (SootMethod m : new ArrayList<>(c.getMethods())) {
                if (m.isConcrete()) {
                    m.retrieveActiveBody();
                    methods.add(m);
                }
            }
        }
        for (ListIteratorSafe it = new ListIteratorSafe(methods); it.hasNext(); ) {
            SootMethod m = it.next();
            SootMethod body = splitEntryPoint(m);
            if (body == null) {
                body = reuse.split(m);
            }
            if (body != null) {
                it.add(body);
            }
        }
        List<SootMethod> forkable = new ArrayList<>();
        for (SootMethod m : methods) {
            calls.rewrite(m.getActiveBody());
            if (hasTwin(m)) {
                forkable.add(m);
            }
        }
        loops = new ServiceLoops(config, forkable, methods);
        loops.analyze();
        microFork = new MicroFork(loops);
        shared = new SharedVariables(loops);
        shared.declare();

        fields = new ShadowFields(names, config);
        for (SootClass c : classes) {
            fields.addTo(c);
        }
        for (SootMethod m : methods) {
            try {
                instrument(m, fields);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Cannot instrument " + m, e);
            }
        }
    }

    /** Iterates over a list while methods are appended to it. */
    private static final class ListIteratorSafe {
        private final List<SootMethod> list;
        private int i;

        ListIteratorSafe(List<SootMethod> list) {
            this.list = list;
        }

        boolean hasNext() {
            return i < list.size();
        }

        SootMethod next() {
            return list.get(i++);
        }

        void add(SootMethod m) {
            list.add(m);
        }
    }

    private static boolean hasTwin(SootMethod m) {
        return !m.isConstructor() && !m.isStaticInitializer() && !m.getDeclaringClass().isInterface();
    }

    private void instrument(SootMethod m, ShadowFields fields) {
        Body b = m.getActiveBody();
        if (m.isStaticInitializer()) {
            Local s = Code.local(b, "scope", Code.SCOPE);
            Code.around(b, Code.listOf(J.newAssignStmt(s, Code.call(UTIL, "suspend"))),
                    () -> Code.listOf(Code.invoke(Code.call(UTIL, "close", s))));
            return;
        }
        if (!hasTwin(m)) {
            if (m.isConstructor()) {
                rememberCreator(m);
            }
            if (m.isConstructor()) {
                fields.redirectConstructor(b);
            } else {
                fields.redirectAll(b);
            }
            enterMonitorsOfBothModes(b);
            return;
        }
        boolean traced = Reuse.isLoad(m) || Config.matches(config.trace, m.getDeclaringClass().getName())
                && (m.getModifiers() & Modifier.SYNTHETIC) == 0 && !reuse.isSplit(m);
        boolean forks = microFork.appliesTo(m);
        if (m.isSynchronized() || traced || forks || fields.isUsedIn(b) || hasMonitors(b) || reportsErrors(b)
                || SharedVariables.changesObjects(b)) {
            generateTwin(m, fields, traced, forks);
        }
        addSwitches(m);
    }

    // ---- pilot methods ----

    private void generateTwin(SootMethod m, ShadowFields fields, boolean traced, boolean forks) {
        SootClass c = m.getDeclaringClass();
        int st = m.getModifiers() & Modifier.STATIC;
        SootMethod twin = Code.newMethod(c, m.getName() + PILOT, m.getParameterTypes(), m.getReturnType(),
                Modifier.PRIVATE | Code.SYNTHETIC | st);
        twin.setExceptions(m.getExceptions());
        Body original = m.getActiveBody();
        if (forks) {
            MicroFork.sinkAllocations(original);
        }
        Body b = (Body) original.clone();
        twin.setActiveBody(b);
        twins++;

        List<MicroFork.Site> sites = forks ? microFork.sitesOf(m, original) : Collections.emptyList();
        List<MicroFork.Site> twinSites = MicroFork.translate(sites, original, b);

        boolean wasSynchronized = m.isSynchronized();
        if (wasSynchronized) {
            // The JVM acquires the lock of a synchronized method before the method can check the mode.
            SootMethod locked = Code.newMethod(c, m.getName() + "$sync", m.getParameterTypes(), m.getReturnType(),
                    Modifier.PRIVATE | Modifier.SYNCHRONIZED | Code.SYNTHETIC | st);
            locked.setExceptions(m.getExceptions());
            m.setModifiers(m.getModifiers() & ~Modifier.SYNCHRONIZED);
            m.setActiveBody(null);
            locked.setActiveBody(original);
            new Code.Builder(m).returnCall(locked);
        }
        microFork.instrumentOriginal(original, twin, sites);
        enterOriginalMonitors(original);
        if (wasSynchronized) {
            Code.prologue(original, Code.listOf(Code.invoke(Code.call(LOCKS, "originalEntered", monitorOf(original)))));
        }

        if (traced) {
            trace(original, Reuse.stepName(m)); // for recorded recoveries
        }

        List<Local> kept = shared.instrument(b);
        fields.redirectAll(b);
        enterPhantomMonitors(b);
        reportErrors(b);
        // From the innermost to the outermost: a forked thread jumps after the scopes and locks around the
        // call site are entered.
        if (!twinSites.isEmpty()) {
            microFork.instrumentTwin(b, twinSites);
            kept.forEach(l -> Code.prologue(b, Code.listOf(J.newAssignStmt(l, NullConstant.v()))));
        }
        if (traced) {
            trace(b, Reuse.stepName(m));
        }
        if (wasSynchronized) {
            Value monitor = monitorOf(b);
            Code.around(b, Code.listOf(Code.invoke(Code.call(LOCKS, "phantomEnter", monitor))),
                    () -> Code.listOf(Code.invoke(Code.call(LOCKS, "phantomExit", monitor))));
        }

        Body body = m.getActiveBody();
        List<Unit> call = new ArrayList<>();
        InvokeExpr e = Code.callDirect(twin, m.isStatic() ? null : body.getThisLocal(), Code.identityValues(body));
        Local result = null;
        if (m.getReturnType() instanceof VoidType) {
            call.add(Code.invoke(e));
        } else {
            result = Code.local(body, "result", m.getReturnType());
            call.add(J.newAssignStmt(result, e));
        }
        Code.returnIf(body, Code.call(UTIL, "isDryRun"), call, result);
    }

    /** Makes a body one step of the execution tree. */
    private static void trace(Body b, String step) {
        Local s = Code.local(b, "span", Code.SCOPE);
        Code.around(b, Code.listOf(J.newAssignStmt(s,
                        Code.call("org.pilot.trace.TraceRecorder", "enterMethod", StringConstant.v(step)))),
                () -> Code.listOf(Code.invoke(Code.call(UTIL, "close", s))));
    }

    // ---- locks ----

    private static Value monitorOf(Body b) {
        return b.getMethod().isStatic()
                ? ClassConstant.fromType(b.getMethod().getDeclaringClass().getType()) : b.getThisLocal();
    }

    private static boolean hasMonitors(Body b) {
        for (Unit u : b.getUnits()) {
            if (u instanceof MonitorStmt) {
                return true;
            }
        }
        return false;
    }

    /** Notifies the runtime when production enters a section that a phantom thread is in. */
    private static void enterOriginalMonitors(Body b) {
        Code.eachUnit(b, u -> {
            if (u instanceof EnterMonitorStmt) {
                b.getUnits().insertAfter(Code.invoke(
                        Code.call(LOCKS, "originalEntered", ((EnterMonitorStmt) u).getOp())), u);
            }
        });
    }

    /**
     * For methods without a pilot version, such as constructors: selects the object to lock when a
     * section is entered. In production it is the original one.
     */
    private static void enterMonitorsOfBothModes(Body b) {
        Map<Value, Local> selected = new HashMap<>();
        Code.eachUnit(b, u -> {
            if (!(u instanceof MonitorStmt)) {
                return;
            }
            Value o = ((MonitorStmt) u).getOp();
            Local lock = selected.computeIfAbsent(o, k -> Code.local(b, "lock", Code.OBJECT));
            if (u instanceof EnterMonitorStmt) {
                b.getUnits().insertBefore(J.newAssignStmt(lock, Code.call(LOCKS, "enter", o)), u);
                b.getUnits().insertAfter(Code.invoke(Code.call(LOCKS, "originalEntered", o)), u);
            } else {
                b.getUnits().insertBefore(Code.invoke(Code.call(LOCKS, "exit", o)), u);
            }
            ((MonitorStmt) u).setOp(lock);
        });
    }

    private static void enterPhantomMonitors(Body b) {
        Code.eachUnit(b, u -> {
            if (u instanceof MonitorStmt) {
                String hook = u instanceof EnterMonitorStmt ? "phantomEnter" : "phantomExit";
                b.getUnits().swapWith(u, Code.invoke(Code.call(LOCKS, hook, ((MonitorStmt) u).getOp())));
            }
        });
    }

    // ---- error reports ----

    private Value reportedError(Unit u) {
        if (!((Stmt) u).containsInvokeExpr() || ((Stmt) u).getInvokeExpr() instanceof DynamicInvokeExpr) {
            return null;
        }
        InvokeExpr e = ((Stmt) u).getInvokeExpr();
        for (Config.MethodRef r : config.errorReports) {
            if (r.method.equals(e.getMethodRef().name())
                    && Code.isSubtype(e.getMethodRef().declaringClass().getName(), r.cls)) {
                Value v = CallRewriter.argument(e, r);
                if (v != null && Code.isSubtype(v.getType(), Code.THROWABLE)) {
                    config.used(r);
                    return v;
                }
            }
        }
        return null;
    }

    private boolean reportsErrors(Body b) {
        for (Unit u : b.getUnits()) {
            if (reportedError(u) != null) {
                return true;
            }
        }
        return false;
    }

    private void reportErrors(Body b) {
        Code.eachUnit(b, u -> {
            Value v = reportedError(u);
            if (v != null) {
                b.getUnits().insertBefore(Code.invoke(Code.call(UTIL, "error", v)), u);
            }
        });
    }

    // ---- entry points ----

    /**
     * Moves run() of a Thread subclass, and doFilter() of a configured filter, to a method of their
     * own and puts code around it that enters and leaves pilot mode.
     *
     * @return the new method, or null
     */
    private SootMethod splitEntryPoint(SootMethod m) {
        SootClass c = m.getDeclaringClass();
        boolean run = m.getSubSignature().equals("void run()") && !c.isInterface() && !m.isStatic()
                && Code.isSubtype(c.getName(), "java.lang.Thread");
        boolean filter = m.getName().equals("doFilter") && m.getParameterCount() == 3
                && config.servletFilters.contains(c.getName());
        if (!run && !filter) {
            return null;
        }
        SootMethod body = Code.newMethod(c, m.getName() + "$body", m.getParameterTypes(), VoidType.v(),
                Modifier.PRIVATE | Code.SYNTHETIC | m.getModifiers() & Modifier.SYNCHRONIZED);
        body.setExceptions(m.getExceptions());
        body.setActiveBody(m.getActiveBody());
        m.setModifiers(m.getModifiers() & ~Modifier.SYNCHRONIZED);

        Code.Builder b = new Code.Builder(m);
        Local t = b.local(Code.THROWABLE);
        Unit handler = J.newIdentityStmt(t, J.newCaughtExceptionRef());
        if (run) {
            Local scope = b.let(Code.SCOPE, Code.call(THREADS, "enter", b.self));
            Unit begin = b.add(Code.invoke(Code.callDirect(body, b.self, b.params)));
            Unit end = b.add(Code.invoke(Code.call(UTIL, "close", scope)));
            b.add(J.newReturnVoidStmt());
            b.add(handler);
            b.call(Code.call(THREADS, "failed", t));
            b.call(Code.call(UTIL, "close", scope));
            b.add(J.newThrowStmt(t));
            b.body.getTraps().add(J.newTrap(Code.THROWABLE.getSootClass(), begin, end, handler));
        } else {
            Local request = b.let(HTTP_TYPE, Code.call(HTTP, "enter", b.params.get(0), b.params.get(1)));
            Local response = b.local(m.getParameterType(1));
            Unit begin = b.add(J.newAssignStmt(response, Code.call(HTTP, "response", request)));
            b.call(Code.callDirect(body, b.self, Code.listOf(b.params.get(0), response, b.params.get(2))));
            Unit end = b.add(Code.invoke(Code.call(HTTP, "exit", request)));
            b.add(J.newReturnVoidStmt());
            b.add(handler);
            b.call(Code.call(HTTP, "failed", request, t));
            b.add(J.newReturnVoidStmt());
            b.body.getTraps().add(J.newTrap(Code.THROWABLE.getSootClass(), begin, end, handler));
        }
        return body;
    }

    /** The field with the id of the run that has created an object of a class with a finalizer. */
    private static SootField creatorOf(SootClass c) {
        SootField f = c.getFieldUnsafe("creator$run", IntType.v());
        if (f == null) {
            f = Scene.v().makeSootField("creator$run", IntType.v(),
                    Modifier.PRIVATE | Modifier.TRANSIENT | Code.SYNTHETIC);
            c.addField(f);
        }
        return f;
    }

    private static void rememberCreator(SootMethod constructor) {
        SootClass c = constructor.getDeclaringClass();
        if (!c.declaresMethod("void finalize()")) {
            return;
        }
        Body b = constructor.getActiveBody();
        Unit superCall = Code.superCall(b);
        Local id = Code.local(b, "creator", IntType.v());
        b.getUnits().insertAfter(Code.listOf(J.newAssignStmt(id, Code.call(UTIL, "getPilotID")),
                J.newAssignStmt(J.newInstanceFieldRef(b.getThisLocal(), creatorOf(c).makeRef()), id)), superCall);
    }

    /** Adds configured behaviour at the start of a method, before the mode is checked. */
    private void addSwitches(SootMethod m) {
        String cls = m.getDeclaringClass().getName();
        Body b = m.getActiveBody();
        Value nothing = m.getReturnType() instanceof VoidType ? null : Code.defaultValue(m.getReturnType());
        Config.MethodRef noop = Config.find(config.pilotNoop, cls, m.getName());
        if (noop != null) {
            Code.returnIf(b, Code.call(UTIL, "isDryRun"), Code.none(), nothing);
            config.used(noop);
        }
        if (m.getSubSignature().equals("void finalize()")) {
            // This method runs in production mode and only sees the fields of production.
            Local creator = Code.local(b, "creator", IntType.v());
            Unit go = J.newNopStmt();
            Code.prologue(b, Code.listOf(
                    J.newAssignStmt(creator, J.newInstanceFieldRef(b.getThisLocal(), creatorOf(m.getDeclaringClass()).makeRef())),
                    J.newIfStmt(J.newEqExpr(creator, IntConstant.v(0)), go), J.newReturnVoidStmt(), go));
        }
        Config.MethodRef deferred = Config.find(config.deferred, cls, m.getName());
        if (deferred != null && nothing == null) {
            Local args = Code.local(b, "args", ArrayType.v(Code.OBJECT, 1));
            List<Unit> pack = new ArrayList<>();
            pack.add(J.newAssignStmt(args, J.newNewArrayExpr(Code.OBJECT, IntConstant.v(m.getParameterCount()))));
            for (int i = 0; i < m.getParameterCount(); i++) {
                if (m.getParameterType(i) instanceof PrimType) {
                    throw new IllegalArgumentException("deferred_methods: " + m + " has a primitive parameter");
                }
                pack.add(J.newAssignStmt(J.newArrayRef(args, IntConstant.v(i)), b.getParameterLocal(i)));
            }
            Code.returnIf(b, Code.call("org.pilot.hooks.PilotResources", "deferred",
                    ClassConstant.fromType(m.getDeclaringClass().getType()), StringConstant.v(m.getName()),
                    m.isStatic() ? NullConstant.v() : b.getThisLocal(), args), Code.none(), null);
            Code.prologue(b, pack);
            config.used(deferred);
        }
        Config.MethodRef fault = Config.find(config.fault, cls, m.getName());
        if (fault != null) {
            Code.prologue(b, Code.listOf(Code.invoke(Code.call(FAULTS, "inject",
                    StringConstant.v(fault.shortName()), StringConstant.v(fault.argument)))));
            config.used(fault);
        }
        Config.MethodRef hold = Config.find(config.hold, cls, m.getName());
        if (hold != null) {
            Code.returnIf(b, Code.call(FAULTS, "held", StringConstant.v(hold.shortName())), Code.none(), nothing);
            config.used(hold);
        }
    }
}
