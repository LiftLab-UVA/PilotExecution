package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static edu.uva.liftlab.pilot.Code.J;

/**
 * Redirects calls of library methods to the hooks of the runtime. A hook checks the mode itself, so
 * calls are redirected in all method bodies.
 *
 * The hooks are found by their signature: X.m(a) becomes H.m(x, a) if a hook class H of the runtime
 * has such a static method and X is a subtype of its first parameter.
 */
final class CallRewriter {
    private static final String CONCURRENCY = "org.pilot.concurrency.";
    private static final String HOOKS = "org.pilot.hooks.";
    private static final String FILES = "org.pilot.filesystem.ShadowFiles";
    private static final String FILE = "org.pilot.filesystem.ShadowFile";

    private static final String[] INSTANCE_HOOKS = {
            FILES, FILE, HOOKS + "PilotExecutors", HOOKS + "PilotThreads", HOOKS + "PilotSystem",
            HOOKS + "PilotQueues", HOOKS + "PilotStages", HOOKS + "PilotTasks", HOOKS + "PilotMBeans",
            HOOKS + "PilotUpdaters", HOOKS + "PilotReflection", CONCURRENCY + "LockManager", "org.pilot.zookeeper.ShadowZooKeeper"};

    private static final Map<String, String> STATIC_HOOKS = new HashMap<>();
    private static final Map<String, String> REPLACED_CLASSES = new HashMap<>();
    /** Classes that open a file given by the first argument of their constructor. */
    private static final Map<String, String> OPENERS = new HashMap<>();
    /** Libraries with side effects; calls without a hook are reported. */
    private static final Map<String, Set<String>> SIDE_EFFECTS = new HashMap<>();
    /** Libraries whose calls are not allowed in a run. */
    private static final Set<String> REFUSED = new HashSet<>();

    static {
        STATIC_HOOKS.put("java.nio.file.Files", FILES);
        STATIC_HOOKS.put("java.nio.channels.FileChannel", FILES);
        STATIC_HOOKS.put("java.lang.System", HOOKS + "PilotSystem");
        for (String c : new String[]{"Boolean", "Integer", "Long"}) {
            STATIC_HOOKS.put("java.lang." + c, HOOKS + "PilotSystem"); // these methods read system properties
        }
        STATIC_HOOKS.put("java.lang.Thread", HOOKS + "PilotThreads");
        STATIC_HOOKS.put("java.util.concurrent.CompletableFuture", HOOKS + "PilotExecutors");
        STATIC_HOOKS.put("java.util.concurrent.Executors", HOOKS + "PilotExecutors");
        STATIC_HOOKS.put("java.util.concurrent.ForkJoinTask", HOOKS + "PilotTasks");
        STATIC_HOOKS.put("java.util.concurrent.locks.LockSupport", HOOKS + "PilotThreads");
        STATIC_HOOKS.put("org.apache.commons.io.FileUtils", HOOKS + "PilotFileUtils");

        for (String c : new String[]{"ReentrantLock", "ReentrantReadWriteLock"}) {
            REPLACED_CLASSES.put("java.util.concurrent.locks." + c, CONCURRENCY + c + "Wrapper");
        }
        for (String c : new String[]{"CountDownLatch", "Semaphore"}) {
            REPLACED_CLASSES.put("java.util.concurrent." + c, CONCURRENCY + c + "Wrapper");
        }

        for (String c : new String[]{"java.io.FileInputStream", "java.io.FileReader", "java.util.zip.ZipFile",
                "java.util.jar.JarFile"}) {
            OPENERS.put(c, "forRead");
        }
        for (String c : new String[]{"FileOutputStream", "FileWriter", "PrintWriter", "PrintStream"}) {
            OPENERS.put("java.io." + c, "forWrite");
        }
        OPENERS.put("java.io.RandomAccessFile", "forAccess");
        OPENERS.put("java.util.Scanner", "forRead");

        SIDE_EFFECTS.put("java.nio.file.Files", null);
        SIDE_EFFECTS.put("org.apache.commons.io.FileUtils", null);
        SIDE_EFFECTS.put("org.apache.zookeeper.ZooKeeper", null);
        SIDE_EFFECTS.put("java.util.concurrent.locks.StampedLock", null);
        SIDE_EFFECTS.put("java.util.concurrent.CyclicBarrier", null);
        SIDE_EFFECTS.put("java.util.concurrent.Exchanger", null);
        SIDE_EFFECTS.put("java.util.concurrent.Phaser", new HashSet<>(Arrays.asList("arriveAndAwaitAdvance",
                "awaitAdvance", "awaitAdvanceInterruptibly")));
        // Network calls other than HTTP, which do not carry the id of the run.
        SIDE_EFFECTS.put("java.net.Socket", new HashSet<>(Arrays.asList("connect", "getOutputStream")));
        SIDE_EFFECTS.put("java.nio.channels.SocketChannel", new HashSet<>(Arrays.asList("connect")));
        SIDE_EFFECTS.put("java.io.File", new HashSet<>(Arrays.asList("setReadOnly", "setWritable", "setReadable",
                "setExecutable", "createTempFile")));
        for (String c : new String[]{"java.net.URL", "java.net.HttpURLConnection"}) {
            SIDE_EFFECTS.put(c, new HashSet<>(Arrays.asList("openConnection", "openStream", "connect")));
        }
        // Calls that start other programs or change the state of the whole process.
        refuse("java.lang.ProcessBuilder", "start");
        refuse("java.lang.Runtime", "exec", "load", "loadLibrary");
        refuse("java.lang.System", "setOut", "setErr", "setIn", "setSecurityManager");
        refuse("java.lang.Thread", "stop", "suspend", "resume", "setDefaultUncaughtExceptionHandler");
        refuse("java.util.Locale", "setDefault");
        refuse("java.util.TimeZone", "setDefault");
        refuse("java.security.Security", "addProvider", "insertProviderAt", "removeProvider", "setProperty");
        refuse("java.net.URL", "setURLStreamHandlerFactory");
        refuse("java.net.HttpURLConnection", "setFollowRedirects", "setDefaultHostnameVerifier",
                "setDefaultSSLSocketFactory");
        refuse("java.util.logging.Logger", "setLevel", "addHandler", "removeHandler");
    }

    private static void refuse(String cls, String... methods) {
        SIDE_EFFECTS.computeIfAbsent(cls, k -> new HashSet<>()).addAll(Arrays.asList(methods));
        for (String m : methods) {
            REFUSED.add(cls + "." + m);
        }
    }

    /** Methods of these libraries that only read. */
    private static final Set<String> HARMLESS = new HashSet<>(Arrays.asList("getSessionId", "getSessionPasswd",
            "getSessionTimeout", "getState", "getConfig", "getClientConfig", "testableLocalSocketAddress",
            "testableRemoteSocketAddress", "toString", "getSaslClient", "sync", "isSymbolicLink"));

    private final Config config;
    private final Map<String, List<SootMethod>> instanceHooks = new HashMap<>();
    /** Calls that the runtime does not isolate, with the places where they occur. */
    final Map<String, Set<String>> uncovered = new TreeMap<>();
    int redirected;

    CallRewriter(Config config) {
        this.config = config;
        for (String h : INSTANCE_HOOKS) {
            for (SootMethod m : Code.cls(h).getMethods()) {
                if (m.isStatic() && m.isPublic() && m.getParameterCount() > 0
                        && m.getParameterType(0) instanceof RefType) {
                    instanceHooks.computeIfAbsent(m.getName(), k -> new ArrayList<>()).add(m);
                }
            }
        }
    }

    /** @return whether the body was changed */
    boolean rewrite(Body b) {
        int before = redirected;
        Code.eachUnit(b, u -> {
            if (u instanceof AssignStmt && ((AssignStmt) u).getRightOp() instanceof NewExpr) {
                String r = REPLACED_CLASSES.get(((NewExpr) ((AssignStmt) u).getRightOp()).getBaseType().getClassName());
                if (r != null) {
                    ((AssignStmt) u).setRightOp(J.newNewExpr(Code.cls(r).getType()));
                    redirected++;
                }
            }
            if (((Stmt) u).containsInvokeExpr()) {
                rewriteCall(b, (Stmt) u);
            }
        });
        return redirected != before;
    }

    private void rewriteCall(Body b, Stmt s) {
        InvokeExpr e = s.getInvokeExpr();
        SootMethodRef m = e.getMethodRef();
        if (e instanceof DynamicInvokeExpr) {
            rewriteHandles(b, s, (DynamicInvokeExpr) e);
            return;
        }
        String owner = m.declaringClass().getName();
        if (e instanceof SpecialInvokeExpr) {
            if (m.name().equals("<init>")) {
                rewriteConstructor(b, s, (SpecialInvokeExpr) e, owner);
            } else if (m.name().equals("execute") && owner.startsWith("java.")
                    && Code.isSubtype(owner, "java.util.concurrent.ThreadPoolExecutor")) {
                redirectSuperExecute(b, s, e);
            }
            return; // super.m() must reach the superclass
        }
        for (Config.MethodRef r : config.httpSend) {
            if (r.method.equals(m.name()) && Code.isSubtype(owner, r.cls)) {
                Value request = r.argument == null || r.argument.equals("this")
                        ? ((InstanceInvokeExpr) e).getBase() : argument(e, r);
                if (request != null) {
                    b.getUnits().insertBefore(Code.invoke(Code.call(HOOKS + "PilotHttp", "inject", request)), s);
                    config.used(r);
                    redirected++;
                }
            }
        }
        for (Config.MethodRef r : config.callbacks) {
            if (r.method.equals(m.name()) && Code.isSubtype(owner, r.cls) && argument(e, r) != null) {
                int i = r.index();
                Type type = m.parameterType(i);
                if (!(type instanceof RefType) || !((RefType) type).getSootClass().isInterface()) {
                    continue; // another overload is called
                }
                Local wrapped = Code.local(b, "callback", Code.OBJECT);
                Local cast = Code.local(b, "callback", type);
                b.getUnits().insertBefore(J.newAssignStmt(wrapped,
                        Code.call(HOOKS + "PilotCallbacks", "wrap", e.getArg(i), StringConstant.v(r.detail()))), s);
                b.getUnits().insertBefore(J.newAssignStmt(cast, J.newCastExpr(wrapped, type)), s);
                e.setArg(i, cast);
                config.used(r);
                redirected++;
            }
        }
        for (Config.MethodRef r : config.resources) {
            if (r.method.equals(m.name()) && Code.isSubtype(owner, r.cls) && e instanceof InstanceInvokeExpr) {
                skipForShared(b, s, ((InstanceInvokeExpr) e).getBase());
                config.used(r);
                redirected++;
                return;
            }
        }
        SootMethod hook = hookFor(m, e instanceof StaticInvokeExpr);
        if (hook == null) {
            String library = note(b, owner, m.name());
            if (library != null) {
                if (HARMLESS.contains(m.name())) {
                    return;
                }
                boolean changes = REFUSED.contains(library + "." + m.name())
                        || library.equals("org.apache.zookeeper.ZooKeeper") && !m.name().startsWith("get");
                b.getUnits().insertBefore(Code.invoke(Code.call(HOOKS + "PilotResources",
                        changes ? "refuse" : "notIsolated", StringConstant.v(library + "." + m.name()))), s);
            }
            return;
        }
        List<Value> args = new ArrayList<>(e.getArgs());
        if (e instanceof InstanceInvokeExpr) {
            args.add(0, ((InstanceInvokeExpr) e).getBase());
        }
        StaticInvokeExpr call = J.newStaticInvokeExpr(hook.makeRef(), args);
        redirected++;
        if (s instanceof AssignStmt && !hook.getReturnType().equals(m.returnType())) {
            // The class of the application declares a more specific return type than the library.
            Local general = Code.local(b, "hook", hook.getReturnType());
            b.getUnits().insertBefore(J.newAssignStmt(general, call), s);
            ((AssignStmt) s).setRightOp(J.newCastExpr(general, m.returnType()));
        } else {
            s.getInvokeExprBox().setValue(call);
        }
    }

    /** if (!PhantomExecutors.redirected(this, r)) super.execute(r); */
    private static void redirectSuperExecute(Body b, Stmt call, InvokeExpr e) {
        Unit after = J.newNopStmt();
        b.getUnits().insertAfter(after, call);
        Local done = Code.local(b, "redirected", BooleanType.v());
        b.getUnits().insertBefore(Code.listOf(J.newAssignStmt(done, Code.call(CONCURRENCY + "PhantomExecutors",
                "redirected", ((SpecialInvokeExpr) e).getBase(), e.getArg(0))),
                J.newIfStmt(J.newNeExpr(done, IntConstant.v(0)), after)), call);
    }

    /** if (!State.isShared(target)) call; with the default value as the result otherwise. */
    private static void skipForShared(Body b, Stmt call, Value target) {
        Unit after = J.newNopStmt();
        b.getUnits().insertAfter(after, call);
        Local shared = Code.local(b, "shared", BooleanType.v());
        List<Unit> before = Code.listOf(J.newAssignStmt(shared, Code.call("org.pilot.State", "isShared", target)));
        if (call instanceof AssignStmt) {
            Value result = ((AssignStmt) call).getLeftOp();
            before.add(J.newAssignStmt(result, Code.defaultValue(result.getType())));
        }
        before.add(J.newIfStmt(J.newNeExpr(shared, IntConstant.v(0)), after));
        before.forEach(u -> b.getUnits().insertBefore(u, call));
    }

    /** The argument that a configuration entry selects, or null if this overload has none. */
    static Value argument(InvokeExpr e, Config.MethodRef r) {
        int i = r.index();
        return i < e.getArgCount() ? e.getArg(i) : null;
    }

    private SootMethod hookFor(SootMethodRef m, boolean isStatic) {
        String owner = m.declaringClass().getName();
        if (isStatic) {
            String h = STATIC_HOOKS.get(owner);
            if (h == null && Code.isSubtype(owner, "java.lang.Thread")) {
                h = STATIC_HOOKS.get("java.lang.Thread");
            }
            SootMethod hook = h == null ? null : Code.cls(h).getMethodUnsafe(m.getSubSignature());
            return hook != null && hook.isStatic() && hook.isPublic() ? hook : null;
        }
        SootMethod found = null;
        for (SootMethod h : instanceHooks.getOrDefault(m.name(), new ArrayList<>())) {
            if (Code.isSubtype(m.declaringClass().getType(), h.getParameterType(0))
                    && Code.isSubtype(m.returnType(), h.getReturnType())) {
                List<Type> expected = h.getParameterTypes().subList(1, h.getParameterCount());
                if (expected.equals(m.parameterTypes())) {
                    return h;
                }
                if (narrows(m.parameterTypes(), expected)) {
                    found = h;
                }
            }
        }
        return found;
    }

    /** Whether a class fixed type variables of its superclass, like put(Delayed) for put(Object). */
    private static boolean narrows(List<Type> types, List<Type> general) {
        if (types.size() != general.size()) {
            return false;
        }
        for (int i = 0; i < types.size(); i++) {
            if (!types.get(i).equals(general.get(i))
                    && !(general.get(i).equals(Code.OBJECT) && types.get(i) instanceof RefLikeType)) {
                return false;
            }
        }
        return true;
    }

    private void rewriteConstructor(Body b, Stmt s, SpecialInvokeExpr e, String owner) {
        SootMethodRef m = e.getMethodRef();
        boolean isSuper = b.getMethod().isConstructor() && e.getBase().equals(b.getThisLocal());
        String replaced = REPLACED_CLASSES.get(owner);
        if (replaced != null) {
            if (isSuper) {
                note(b, owner, "<init> of a subclass");
                return;
            }
            SootMethodRef init = Scene.v().makeMethodRef(Code.cls(replaced), "<init>", m.parameterTypes(),
                    VoidType.v(), false);
            s.getInvokeExprBox().setValue(J.newSpecialInvokeExpr((Local) e.getBase(), init, e.getArgs()));
            return;
        }
        if (!isSuper && Code.isSubtype(owner, "java.util.concurrent.ExecutorService")) {
            b.getUnits().insertAfter(Code.invoke(Code.call(CONCURRENCY + "PhantomExecutors", "created", e.getBase())), s);
            redirected++;
            return;
        }
        if (!isSuper && Code.isSubtype(owner, "java.lang.Thread")) {
            b.getUnits().insertAfter(Code.invoke(Code.call("org.pilot.State", "own", e.getBase())), s);
            redirected++;
            return;
        }
        if (owner.equals("java.util.concurrent.ExecutorCompletionService")) {
            Local pool = Code.local(b, "pool", m.parameterType(0));
            b.getUnits().insertBefore(J.newAssignStmt(pool, Code.call(HOOKS + "PilotExecutors",
                    "forCompletionService", e.getArg(0))), s);
            e.setArg(0, pool);
            redirected++;
            return;
        }
        String mode = OPENERS.get(owner);
        if (mode == null || e.getArgCount() == 0) {
            return;
        }
        String type = m.parameterType(0).toString();
        boolean contentNotPath = owner.equals("java.util.Scanner") && type.equals("java.lang.String");
        if (contentNotPath || !type.equals("java.io.File") && !type.equals("java.lang.String")) {
            return;
        }
        List<Type> types = Code.listOf(m.parameterType(0));
        List<Value> args = Code.listOf(e.getArg(0));
        if (mode.equals("forAccess") || mode.equals("forWrite") && e.getArgCount() > 1
                && m.parameterType(1) instanceof BooleanType) {
            types.add(m.parameterType(1));
            args.add(e.getArg(1));
        }
        SootMethodRef hook = Scene.v().makeMethodRef(Code.cls(FILE), mode, types, m.parameterType(0), true);
        Local file = Code.local(b, "file", m.parameterType(0));
        b.getUnits().insertBefore(J.newAssignStmt(file, J.newStaticInvokeExpr(hook, args)), s);
        e.setArg(0, file);
        redirected++;
        if (!isSuper && owner.equals("java.io.FileOutputStream")) {
            createByHook(b, s, e);
        }
        if (!isSuper && owner.equals("java.io.RandomAccessFile")) {
            b.getUnits().insertAfter(Code.invoke(Code.call("org.pilot.filesystem.PrivateFiles", "created",
                    e.getBase())), s);
        }
    }

    /** f = new FileOutputStream(args) becomes f = ShadowFile.create(args), which can return a subclass. */
    private static void createByHook(Body b, Stmt init, SpecialInvokeExpr e) {
        UnitPatchingChain units = b.getUnits();
        Unit created = units.getPredOf(init);
        List<Unit> copies = new ArrayList<>();
        Set<Value> names = null;
        while (created != null && (names = names(units, created, init, copies)) != null && !names.contains(e.getBase())) {
            created = units.getPredOf(created);
        }
        if (created == null || names == null) {
            return;
        }
        ((AssignStmt) created).setRightOp(NullConstant.v());
        copies.forEach(units::remove);
        names.remove(e.getBase());
        for (Value name : names) {
            units.insertAfter(J.newAssignStmt(name, e.getBase()), init);
        }
        SootMethodRef hook = Scene.v().makeMethodRef(Code.cls(FILE), "create", e.getMethodRef().parameterTypes(),
                RefType.v("java.io.FileOutputStream"), true);
        units.swapWith(init, J.newAssignStmt(e.getBase(), J.newStaticInvokeExpr(hook, e.getArgs())));
    }

    /**
     * Finds the local variables that refer to the object created by a statement before its constructor
     * is called.
     *
     * @param copies receives the statements that assign the object to another variable
     * @return empty if the statement creates no such object, null if the object is used in another way
     */
    private static Set<Value> names(UnitPatchingChain units, Unit created, Unit init, List<Unit> copies) {
        Set<Value> names = new HashSet<>();
        copies.clear();
        if (!(created instanceof AssignStmt) || !(((AssignStmt) created).getRightOp() instanceof NewExpr)
                || !((AssignStmt) created).getRightOp().getType().toString().equals("java.io.FileOutputStream")) {
            return names;
        }
        names.add(((AssignStmt) created).getLeftOp());
        for (Unit u = units.getSuccOf(created); u != init; u = units.getSuccOf(u)) {
            if (u instanceof AssignStmt && names.contains(((AssignStmt) u).getRightOp())
                    && ((AssignStmt) u).getLeftOp() instanceof Local) {
                names.add(((AssignStmt) u).getLeftOp());
                copies.add(u);
            } else if (u.getUseAndDefBoxes().stream().anyMatch(box -> names.contains(box.getValue()))) {
                return null;
            }
        }
        return names;
    }

    /** Method references such as zk::close or File::exists. */
    private void rewriteHandles(Body b, Stmt s, DynamicInvokeExpr e) {
        List<Value> bootstrap = new ArrayList<>(e.getBootstrapArgs());
        SootMethodRef site = e.getMethodRef();
        List<Type> captured = new ArrayList<>(site.parameterTypes());
        boolean changed = false;
        for (int i = 0; i < bootstrap.size(); i++) {
            if (!(bootstrap.get(i) instanceof MethodHandle) || !((MethodHandle) bootstrap.get(i)).isMethodRef()) {
                continue;
            }
            MethodHandle h = (MethodHandle) bootstrap.get(i);
            SootMethodRef m = h.getMethodRef();
            String owner = m.declaringClass().getName();
            if (h.getKind() == MethodHandle.Kind.REF_INVOKE_CONSTRUCTOR.getValue()) {
                String r = REPLACED_CLASSES.get(owner);
                if (r != null) {
                    bootstrap.set(i, MethodHandle.v(Scene.v().makeMethodRef(Code.cls(r), "<init>",
                            m.parameterTypes(), VoidType.v(), false), h.getKind()));
                    changed = true;
                } else if (OPENERS.containsKey(owner)) {
                    note(b, owner, "::new");
                }
                continue;
            }
            boolean isStatic = h.getKind() == MethodHandle.Kind.REF_INVOKE_STATIC.getValue();
            if (h.getKind() == MethodHandle.Kind.REF_INVOKE_SPECIAL.getValue()) {
                continue;
            }
            SootMethod hook = hookFor(m, isStatic);
            if (hook != null) {
                bootstrap.set(i, MethodHandle.v(hook.makeRef(), MethodHandle.Kind.REF_INVOKE_STATIC.getValue()));
                if (!isStatic && !captured.isEmpty()) {
                    captured.set(0, hook.getParameterType(0)); // must be the exact type of the parameter
                }
                changed = true;
            } else {
                note(b, owner, m.name());
            }
        }
        if (changed) {
            SootMethodRef ref = Scene.v().makeMethodRef(site.declaringClass(), site.name(), captured,
                    site.returnType(), true);
            s.getInvokeExprBox().setValue(J.newDynamicInvokeExpr(e.getBootstrapMethodRef(), bootstrap, ref,
                    e.getHandleTag(), e.getArgs()));
            redirected++;
        }
    }

    /** @return the library class with side effects whose method is called, or null */
    private String note(Body b, String owner, String method) {
        String library = null;
        for (Map.Entry<String, Set<String>> e : SIDE_EFFECTS.entrySet()) {
            boolean mentioned = e.getValue() == null
                    ? owner.equals(e.getKey()) || Code.isSubtype(owner, e.getKey()) && Code.cls(e.getKey()).declaresMethodByName(method)
                    : e.getValue().contains(method) && Code.isSubtype(owner, e.getKey());
            if (mentioned) {
                library = e.getKey();
            }
        }
        if (library != null || REPLACED_CLASSES.containsKey(owner) && method.contains("subclass")
                || OPENERS.containsKey(owner) && method.equals("::new")) {
            uncovered.computeIfAbsent((library == null ? owner : library) + "." + method, k -> new HashSet<>())
                    .add(b.getMethod().getDeclaringClass().getName() + "." + b.getMethod().getName());
        }
        return library;
    }
}
