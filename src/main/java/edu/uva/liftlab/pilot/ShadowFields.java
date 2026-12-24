package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static edu.uva.liftlab.pilot.Code.J;

/**
 * State isolation (paper section 4.4.1). A field f gets a shadow and the id of the run that the
 * shadow belongs to, and is used by pilot code only through generated static methods:
 *
 * <pre>
 * f$get(o)     value for the current mode; the first use in a run copies the original
 * f$set(o, v)
 * f$adopt(o)   in constructors: takes over the value that was just assigned
 * </pre>
 */
final class ShadowFields {
    private static final String STATE = "org.pilot.State";
    private static final String UTIL = "org.pilot.PilotUtil";
    private static final Set<String> IMMUTABLE = new HashSet<>(Arrays.asList(
            "java.lang.String", "java.lang.Class", "java.lang.Integer", "java.lang.Long", "java.lang.Boolean",
            "java.lang.Double", "java.lang.Float", "java.lang.Short", "java.lang.Byte", "java.lang.Character",
            "java.util.regex.Pattern", "java.nio.charset.Charset", "java.util.concurrent.TimeUnit",
            "java.util.Locale", "java.io.File", "java.nio.file.Path", "org.slf4j.Logger",
            "java.util.concurrent.locks.ReentrantLock", "java.util.concurrent.locks.ReentrantReadWriteLock",
            "java.util.concurrent.locks.Lock", "java.util.concurrent.locks.Condition",
            "java.util.concurrent.locks.ReadWriteLock", "java.util.concurrent.CountDownLatch",
            "java.util.concurrent.Semaphore",
            "java.util.concurrent.ExecutorService", "java.util.concurrent.Executor"));

    private final Set<SootField> shadowed = new HashSet<>();
    private final Set<String> instrumented;
    private final Config config;
    /** Library types that are declared neither as copied nor as shared, with the fields that refer to them. */
    final Map<String, Set<String>> undeclared = new TreeMap<>();

    ShadowFields(Set<String> instrumented, Config config) {
        this.config = config;
        this.instrumented = instrumented;
    }

    void addTo(SootClass c) {
        if (c.isInterface()) {
            return; // constants
        }
        SootClass parent = c.hasSuperclass() ? c.getSuperclass() : c;
        if (!instrumented.contains(parent.getName())) {
            checkDeclared(parent.getName(), "superclass of " + c.getShortName());
        }
        for (SootField f : new ArrayList<>(c.getFields())) {
            if (needsShadow(f)) {
                Type t = f.getType() instanceof ArrayType ? ((ArrayType) f.getType()).baseType : f.getType();
                if (t instanceof RefType) {
                    checkDeclared(t.toString(), c.getShortName() + "." + f.getName());
                }
                shadowed.add(f);
                generate(c, f);
            }
        }
    }

    private void checkDeclared(String name, String use) {
        if (!name.startsWith("java.") && !IMMUTABLE.contains(name)
                && !config.instruments(name) && !Config.matches(config.copiedTypes, name)
                && !Config.matches(config.sharedTypes, name)) {
            undeclared.computeIfAbsent(name, k -> new TreeSet<>()).add(use);
        }
    }

    private boolean needsShadow(SootField f) {
        if (f.isStatic() && (f.getModifiers() & Modifier.SYNTHETIC) != 0) {
            return false; // $assertionsDisabled, $VALUES, switch maps
        }
        if (f.getName().equals("serialVersionUID")) {
            return false;
        }
        if (!f.isFinal()) {
            return true;
        }
        Type t = f.getType();
        if (t instanceof PrimType) {
            return false;
        }
        if (t instanceof RefType) {
            String name = ((RefType) t).getClassName();
            if (IMMUTABLE.contains(name)) {
                return false;
            }
            // Objects with shadow fields of their own are not copied, see LibraryCopy.
            return !(instrumented.contains(name) && !((RefType) t).getSootClass().isInterface()
                    && !((RefType) t).getSootClass().isAbstract() && !inheritsState(((RefType) t).getSootClass())
                    && !Code.isSubtype(name, "java.util.Collection") && !Code.isSubtype(name, "java.util.Map")
                    && !Code.isSubtype(name, "java.lang.ThreadLocal"));
        }
        return true;
    }

    /** Whether c may inherit state that has no shadow, see copyInherited() in the runtime. */
    private boolean inheritsState(SootClass c) {
        while (c.hasSuperclass() && !c.getName().startsWith("java.")) {
            if (Config.matches(config.copiedTypes, c.getName())) {
                return true;
            }
            c = c.getSuperclass();
        }
        return !c.getName().startsWith("java.lang.") || c.getName().startsWith("java.lang.ref.");
    }

    /** A constant of an interface, which cannot have a shadow, but may be a collection or an array. */
    private boolean isMutableConstant(SootField f) {
        return f != null && f.getDeclaringClass().isInterface() && f.getType() instanceof RefLikeType
                && !IMMUTABLE.contains(f.getType().toString()) && instrumented.contains(f.getDeclaringClass().getName());
    }

    private static Value ref(SootField f, Local o) {
        return f.isStatic() ? J.newStaticFieldRef(f.makeRef()) : J.newInstanceFieldRef(o, f.makeRef());
    }

    private void generate(SootClass c, SootField f) {
        int st = f.getModifiers() & Modifier.STATIC;
        int own = Modifier.PRIVATE | Modifier.TRANSIENT | Code.SYNTHETIC | st;
        SootField shadow = Scene.v().makeSootField(f.getName() + "$shadow", f.getType(),
                own | f.getModifiers() & Modifier.VOLATILE);
        SootField run = Scene.v().makeSootField(f.getName() + "$run", IntType.v(), own | Modifier.VOLATILE);
        c.addField(shadow);
        c.addField(run);

        // Code that may access the field may call the accessors, also through a public subclass.
        int access = f.isPrivate() ? Modifier.PRIVATE
                : f.isPublic() || f.isProtected() ? Modifier.PUBLIC : 0;
        access |= Modifier.STATIC | Code.SYNTHETIC;
        List<Type> self = f.isStatic() ? new ArrayList<>() : Code.listOf((Type) c.getType());

        List<Type> withId = new ArrayList<>(self);
        withId.add(IntType.v());
        SootMethod init = Code.newMethod(c, f.getName() + "$init", withId, VoidType.v(),
                Modifier.PRIVATE | Modifier.STATIC | Code.SYNTHETIC);
        generateInit(init, f, shadow, run);
        generateGet(Code.newMethod(c, f.getName() + "$get", self, f.getType(), access), f, shadow, run, init);
        if (f.isFinal()) {
            generateAdopt(c, f, shadow, run, self);
            return;
        }
        List<Type> withValue = new ArrayList<>(self);
        withValue.add(f.getType());
        generateSet(Code.newMethod(c, f.getName() + "$set", withValue, VoidType.v(), access), f, shadow, run);
        generateAdopt(c, f, shadow, run, self);
    }

    private static Value lockOwner(SootField f, Code.Builder b) {
        return f.isStatic() ? NullConstant.v() : b.params.get(0);
    }

    private static Local object(SootField f, Code.Builder b) {
        return f.isStatic() ? null : b.params.get(0);
    }

    private void generateInit(SootMethod m, SootField f, SootField shadow, SootField run) {
        Code.Builder b = new Code.Builder(m);
        Local o = object(f, b);
        Local id = b.params.get(b.params.size() - 1);
        b.call(Code.call(STATE, "lock", lockOwner(f, b)));
        Unit unlock = Code.invoke(Code.call(STATE, "unlock", lockOwner(f, b)));
        Local r = b.local(IntType.v());
        Unit begin = b.add(J.newAssignStmt(r, ref(run, o)));
        b.add(J.newIfStmt(J.newEqExpr(r, id), unlock));
        Local v = b.let(f.getType(), ref(f, o));
        if (f.getType() instanceof RefLikeType) {
            Local copy = b.let(Code.OBJECT, Code.call(STATE, "copy", v, ClassConstant.fromType(f.getType())));
            Config.MethodRef detached = Config.find(config.detachedFields, f.getDeclaringClass().getName(), f.getName());
            if (detached != null) {
                b.set(copy, Code.call(STATE, "detached", copy));
                config.used(detached);
            }
            b.set(v, J.newCastExpr(copy, f.getType()));
        }
        touch(f, b, o, id);
        b.set(ref(shadow, o), v);
        b.set(ref(run, o), id); // volatile: publishes the shadow
        b.add(unlock);
        if (!f.isStatic() && Config.matches(config.snapshotTypes, f.getDeclaringClass().getName())) {
            b.call(Code.call(STATE, "snapshot", o, id));
        }
        b.add(J.newReturnVoidStmt());
        Local t = b.local(Code.THROWABLE);
        Unit handler = b.add(J.newIdentityStmt(t, J.newCaughtExceptionRef()));
        b.call(Code.call(STATE, "unlock", lockOwner(f, b)));
        b.add(J.newThrowStmt(t));
        b.body.getTraps().add(J.newTrap(Code.THROWABLE.getSootClass(), begin, unlock, handler));
    }

    /** Lets the runtime clear the shadow after the run. */
    private static void touch(SootField f, Code.Builder b, Local o, Local id) {
        if (f.getType() instanceof RefLikeType) {
            b.call(Code.call(STATE, "touched",
                    f.isStatic() ? ClassConstant.fromType(f.getDeclaringClass().getType()) : o, id));
        }
    }

    private void generateGet(SootMethod m, SootField f, SootField shadow, SootField run, SootMethod init) {
        Code.Builder b = new Code.Builder(m);
        Local o = object(f, b);
        Local id = b.let(IntType.v(), Code.call(UTIL, "getPilotID"));
        Unit pilot = J.newNopStmt();
        Unit ready = J.newNopStmt();
        b.add(J.newIfStmt(J.newNeExpr(id, IntConstant.v(0)), pilot));
        b.add(J.newReturnStmt(b.let(f.getType(), ref(f, o))));
        b.add(pilot);
        Local r = b.let(IntType.v(), ref(run, o));
        b.add(J.newIfStmt(J.newEqExpr(r, id), ready));
        List<Value> args = new ArrayList<>(b.params);
        args.add(id);
        b.call(J.newStaticInvokeExpr(init.makeRef(), args));
        b.add(ready);
        b.add(J.newReturnStmt(b.let(f.getType(), ref(shadow, o))));
    }

    private void generateSet(SootMethod m, SootField f, SootField shadow, SootField run) {
        Code.Builder b = new Code.Builder(m);
        Local o = object(f, b);
        Local v = b.params.get(b.params.size() - 1);
        Local id = b.let(IntType.v(), Code.call(UTIL, "getPilotID"));
        Unit pilot = J.newNopStmt();
        b.add(J.newIfStmt(J.newNeExpr(id, IntConstant.v(0)), pilot));
        b.set(ref(f, o), v);
        b.add(J.newReturnVoidStmt());
        b.add(pilot);
        // Throws the NullPointerException for a null object before the lock is taken.
        Local r = b.let(IntType.v(), ref(run, o));
        b.call(Code.call(STATE, "lock", lockOwner(f, b)));
        Unit known = J.newNopStmt();
        b.add(J.newIfStmt(J.newEqExpr(r, id), known));
        touch(f, b, o, id);
        b.add(known);
        b.set(ref(shadow, o), v);
        b.set(ref(run, o), id);
        b.call(Code.call(STATE, "unlock", lockOwner(f, b)));
        b.add(J.newReturnVoidStmt());
    }

    private void generateAdopt(SootClass c, SootField f, SootField shadow, SootField run, List<Type> self) {
        if (f.isStatic()) {
            return;
        }
        SootMethod m = Code.newMethod(c, f.getName() + "$adopt", self, VoidType.v(),
                Modifier.PRIVATE | Modifier.STATIC | Code.SYNTHETIC);
        Code.Builder b = new Code.Builder(m);
        Local o = object(f, b);
        Local id = b.let(IntType.v(), Code.call(UTIL, "getPilotID"));
        Unit end = J.newReturnVoidStmt();
        b.add(J.newIfStmt(J.newEqExpr(id, IntConstant.v(0)), end));
        b.set(ref(shadow, o), b.let(f.getType(), ref(f, o)));
        b.set(ref(run, o), id);
        b.add(end);
    }

    // ---- use ----

    private SootField shadowedField(Value v) {
        if (!(v instanceof FieldRef)) {
            return null;
        }
        SootField f = ((FieldRef) v).getFieldRef().resolve();
        return f != null && shadowed.contains(f) ? f : null;
    }

    boolean isUsedIn(Body b) {
        for (Unit u : b.getUnits()) {
            if (u instanceof AssignStmt && (shadowedField(((AssignStmt) u).getLeftOp()) != null
                    || shadowedField(((AssignStmt) u).getRightOp()) != null
                    || ((AssignStmt) u).getRightOp() instanceof StaticFieldRef && isMutableConstant(
                    ((FieldRef) ((AssignStmt) u).getRightOp()).getFieldRef().resolve()))) {
                return true;
            }
        }
        return false;
    }

    private static StaticInvokeExpr accessor(FieldRef v, SootField f, String kind, Value value) {
        List<Type> types = new ArrayList<>();
        List<Value> args = new ArrayList<>();
        if (v instanceof InstanceFieldRef) {
            types.add(f.getDeclaringClass().getType());
            args.add(((InstanceFieldRef) v).getBase());
        }
        if (value != null) {
            types.add(f.getType());
            args.add(value);
        }
        // The class named by the access, which may be a visible subclass of an invisible one.
        return J.newStaticInvokeExpr(Scene.v().makeMethodRef(v.getFieldRef().declaringClass(),
                f.getName() + kind, types, kind.equals("$get") ? f.getType() : VoidType.v(), true), args);
    }

    private void redirect(Body b, AssignStmt s) {
        SootField read = shadowedField(s.getRightOp());
        SootField written = shadowedField(s.getLeftOp());
        if (s.getRightOp() instanceof StaticFieldRef
                && isMutableConstant(((FieldRef) s.getRightOp()).getFieldRef().resolve())) {
            Type type = s.getRightOp().getType();
            Local value = Code.local(b, "constant", type);
            Local copy = Code.local(b, "constant", Code.OBJECT);
            b.getUnits().insertBefore(Code.listOf(J.newAssignStmt(value, s.getRightOp()), J.newAssignStmt(copy,
                    Code.call(STATE, "constant", value, ClassConstant.fromType(type)))), s);
            s.setRightOp(J.newCastExpr(copy, type));
        } else if (read != null) {
            s.setRightOp(accessor((FieldRef) s.getRightOp(), read, "$get", null));
        } else if (written != null) {
            b.getUnits().swapWith(s, J.newInvokeStmt(
                    accessor((FieldRef) s.getLeftOp(), written, "$set", s.getRightOp())));
        }
    }

    /** Redirects the field accesses of pilot methods, and of code that serves both modes. */
    void redirectAll(Body b) {
        Code.eachUnit(b, u -> {
            if (u instanceof AssignStmt) {
                redirect(b, (AssignStmt) u);
            }
        });
    }

    /**
     * Constructors serve both modes. Fields of the new object are assigned as before and then
     * adopted, because before super() returns an object cannot be passed to an accessor.
     */
    void redirectConstructor(Body b) {
        Local self = b.getThisLocal();
        Unit superCall = Code.superCall(b);
        boolean before = true;
        Set<SootField> early = new java.util.LinkedHashSet<>();
        for (Unit u : new ArrayList<>(b.getUnits())) {
            if (u == superCall) {
                before = false;
                for (SootField f : early) {
                    b.getUnits().insertAfter(adopt(self, f), u);
                }
            }
            if (!(u instanceof AssignStmt)) {
                continue;
            }
            AssignStmt s = (AssignStmt) u;
            SootField f = shadowedField(s.getLeftOp());
            boolean mine = f != null && s.getLeftOp() instanceof InstanceFieldRef
                    && ((InstanceFieldRef) s.getLeftOp()).getBase().equals(self)
                    && f.getDeclaringClass().equals(b.getMethod().getDeclaringClass());
            if (!mine) {
                redirect(b, s);
            } else if (before) {
                early.add(f);
            } else {
                b.getUnits().insertAfter(adopt(self, f), s);
            }
        }
    }

    private static Unit adopt(Local self, SootField f) {
        return J.newInvokeStmt(J.newStaticInvokeExpr(Scene.v().makeMethodRef(f.getDeclaringClass(),
                f.getName() + "$adopt", Code.listOf((Type) f.getDeclaringClass().getType()), VoidType.v(), true), self));
    }
}
