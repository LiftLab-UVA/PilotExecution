package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;
import soot.jimple.internal.JimpleLocal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Helpers to write Jimple and to look up classes. */
final class Code {
    static final Jimple J = Jimple.v();
    static final RefType OBJECT = RefType.v("java.lang.Object");
    static final RefType THROWABLE = RefType.v("java.lang.Throwable");
    static final RefType SCOPE = RefType.v("io.opentelemetry.context.Scope");
    static final int SYNTHETIC = Modifier.SYNTHETIC;

    private static final Map<String, Boolean> SUBTYPES = new ConcurrentHashMap<>();

    private Code() {
    }

    // ---- classes ----

    static SootClass cls(String name) {
        return Scene.v().forceResolve(name, SootClass.SIGNATURES);
    }

    static boolean isSubtype(String sub, String sup) {
        if (sub.equals(sup) || sup.equals("java.lang.Object")) {
            return true;
        }
        Boolean known = SUBTYPES.get(sub + "<" + sup);
        if (known != null) {
            return known;
        }
        SootClass c = Scene.v().forceResolve(sub, SootClass.HIERARCHY);
        boolean r = c.hasSuperclass() && isSubtype(c.getSuperclass().getName(), sup);
        for (SootClass i : c.getInterfaces()) {
            r |= isSubtype(i.getName(), sup);
        }
        SUBTYPES.put(sub + "<" + sup, r);
        return r;
    }

    static boolean isSubtype(Type sub, Type sup) {
        if (sub.equals(sup)) {
            return true;
        }
        if (sub instanceof RefType && sup instanceof RefType) {
            return isSubtype(((RefType) sub).getClassName(), ((RefType) sup).getClassName());
        }
        return sub instanceof ArrayType && sup.equals(OBJECT);
    }

    // ---- expressions ----

    /** Call of a runtime method, found by name and number of arguments. */
    static StaticInvokeExpr call(String cls, String method, Value... args) {
        SootMethod found = null;
        for (SootMethod m : cls(cls).getMethods()) {
            if (m.isStatic() && m.isPublic() && m.getName().equals(method) && m.getParameterCount() == args.length) {
                if (found != null) {
                    throw new IllegalStateException("ambiguous hook " + cls + "." + method);
                }
                found = m;
            }
        }
        if (found == null) {
            throw new IllegalStateException("The pilot runtime has no method " + cls + "." + method
                    + " with " + args.length + " arguments");
        }
        return J.newStaticInvokeExpr(found.makeRef(), args);
    }

    /** Call of a method of the class being instrumented, without virtual dispatch. */
    static InvokeExpr callDirect(SootMethod m, Local self, List<? extends Value> args) {
        return m.isStatic() ? J.newStaticInvokeExpr(m.makeRef(), args) : J.newSpecialInvokeExpr(self, m.makeRef(), args);
    }

    static Value defaultValue(Type t) {
        if (t instanceof LongType) {
            return LongConstant.v(0);
        } else if (t instanceof DoubleType) {
            return DoubleConstant.v(0);
        } else if (t instanceof FloatType) {
            return FloatConstant.v(0);
        } else if (t instanceof PrimType) {
            return IntConstant.v(0);
        }
        return NullConstant.v();
    }

    static Local local(Body b, String name, Type t) {
        Local l = new JimpleLocal(name + "$" + b.getLocalCount(), t);
        b.getLocals().add(l);
        return l;
    }

    // ---- bodies ----

    static final class Builder {
        final JimpleBody body;
        final Local self;
        final List<Local> params = new ArrayList<>();

        Builder(SootMethod m) {
            body = J.newBody(m);
            m.setActiveBody(body);
            Local s = null;
            if (!m.isStatic()) {
                s = Code.local(body, "this", m.getDeclaringClass().getType());
                add(J.newIdentityStmt(s, J.newThisRef(m.getDeclaringClass().getType())));
            }
            self = s;
            for (int i = 0; i < m.getParameterCount(); i++) {
                Local p = Code.local(body, "p", m.getParameterType(i));
                add(J.newIdentityStmt(p, J.newParameterRef(m.getParameterType(i), i)));
                params.add(p);
            }
        }

        Local local(Type t) {
            return Code.local(body, "v", t);
        }

        Unit add(Unit u) {
            body.getUnits().add(u);
            return u;
        }

        Local let(Type t, Value v) {
            Local l = local(t);
            add(J.newAssignStmt(l, v));
            return l;
        }

        void set(Value to, Value v) {
            add(J.newAssignStmt(to, v));
        }

        void call(InvokeExpr e) {
            add(J.newInvokeStmt(e));
        }

        /** Calls m of the same object or class and returns its result. */
        void returnCall(SootMethod m) {
            InvokeExpr e = callDirect(m, self, params);
            if (m.getReturnType() instanceof VoidType) {
                call(e);
                add(J.newReturnVoidStmt());
            } else {
                add(J.newReturnStmt(let(m.getReturnType(), e)));
            }
        }
    }

    static SootMethod newMethod(SootClass c, String name, List<Type> params, Type ret, int modifiers) {
        SootMethod m = Scene.v().makeSootMethod(name, params, ret, modifiers);
        c.addMethod(m);
        return m;
    }

    /** The first unit after the identity statements for this and the parameters. */
    static Unit firstReal(Body b) {
        for (Unit u : b.getUnits()) {
            if (!(u instanceof IdentityStmt) || ((IdentityStmt) u).getRightOp() instanceof CaughtExceptionRef) {
                return u;
            }
        }
        throw new IllegalStateException("empty body");
    }

    /** Inserts code that runs once per call, even if the first statement is the head of a loop. */
    static void prologue(Body b, List<Unit> code) {
        Unit first = firstReal(b);
        for (Unit u : code) {
            b.getUnits().insertBeforeNoRedirect(u, first);
        }
    }

    /**
     * Code for: if (condition call) return value. The value is computed by the units, if any.
     */
    static void returnIf(Body b, Value condition, List<Unit> units, Value result) {
        List<Unit> code = new ArrayList<>();
        Local c = local(b, "c", BooleanType.v());
        Unit go = J.newNopStmt();
        code.add(J.newAssignStmt(c, condition));
        code.add(J.newIfStmt(J.newEqExpr(c, IntConstant.v(0)), go));
        code.addAll(units);
        code.add(result == null ? J.newReturnVoidStmt() : J.newReturnStmt(result));
        code.add(go);
        prologue(b, code);
    }

    /** The call of super(...) or this(...) in a constructor. */
    static Unit superCall(Body b) {
        for (Unit u : b.getUnits()) {
            if (u instanceof InvokeStmt && ((InvokeStmt) u).getInvokeExpr() instanceof SpecialInvokeExpr) {
                SpecialInvokeExpr e = (SpecialInvokeExpr) ((InvokeStmt) u).getInvokeExpr();
                if (e.getBase().equals(b.getThisLocal()) && e.getMethodRef().name().equals("<init>")) {
                    return u;
                }
            }
        }
        throw new IllegalStateException("no constructor call in " + b.getMethod());
    }

    static List<Value> identityValues(Body b) {
        return new ArrayList<>(b.getParameterLocals());
    }

    /**
     * Runs enter before the body and exit however it ends. Both must keep their state in locals.
     */
    static void around(Body b, List<Unit> enter, Supplier<List<Unit>> exit) {
        PatchingChain<Unit> units = b.getUnits();
        prologue(b, enter);
        Unit begin = J.newNopStmt();
        units.insertAfter(begin, enter.get(enter.size() - 1));
        for (Unit u : new ArrayList<>(units)) {
            if (u instanceof ReturnStmt || u instanceof ReturnVoidStmt) {
                units.insertBefore(exit.get(), u);
            }
        }
        Local t = local(b, "t", THROWABLE);
        Unit handler = J.newIdentityStmt(t, J.newCaughtExceptionRef());
        units.add(handler);
        exit.get().forEach(units::add);
        units.add(J.newThrowStmt(t));
        b.getTraps().add(J.newTrap(THROWABLE.getSootClass(), begin, handler, handler));
    }

    static <T> List<T> listOf(T... elements) {
        return new ArrayList<>(Arrays.asList(elements));
    }

    /** The object on which a call operates, also if the call was replaced by a hook; or null. */
    static Value receiver(InvokeExpr e) {
        if (e instanceof InstanceInvokeExpr) {
            return ((InstanceInvokeExpr) e).getBase();
        }
        return e instanceof StaticInvokeExpr && e.getArgCount() > 0
                && e.getMethodRef().declaringClass().getName().startsWith("org.pilot.hooks.") ? e.getArg(0) : null;
    }

    static Unit invoke(InvokeExpr e) {
        return J.newInvokeStmt(e);
    }

    static List<Unit> none() {
        return Collections.emptyList();
    }

    static void eachUnit(Body b, Consumer<Unit> c) {
        new ArrayList<>(b.getUnits()).forEach(c);
    }
}
