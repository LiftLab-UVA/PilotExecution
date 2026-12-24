package edu.uva.liftlab.pilot;

import soot.*;
import soot.jimple.*;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static edu.uva.liftlab.pilot.Code.J;

/**
 * Lets production take over results of pilot runs (paper 4.6). The body of a configured method
 * moves to m$load, and m becomes, for a transfer,
 *
 * <pre>
 * InputStream m(args) {
 *     String key = PilotCache.key("Class.m", {inputs});
 *     InputStream in = PilotCache.open(key, "Class.m");  // null in pilot mode
 *     return in != null ? in : PilotCache.record(key, m$load(args));
 * }
 * </pre>
 *
 * and for any other result
 *
 * <pre>
 * T m(args) {
 *     String key = PilotCache.key("Class.m", {inputs});
 *     Object value = PilotCache.lookup(key, "Class.m", this);  // null in pilot mode
 *     if (value != null) return (T) value;
 *     CallResult call = PilotCache.start(key, this);
 *     T result = m$load(args);
 *     PilotCache.store(key, call, result);
 *     return result;
 * }
 * </pre>
 *
 * Both methods are instrumented like any other afterwards. The work, m$load, is a step of the
 * execution tree, so that the tree of the recovery shows which steps it did not have to repeat.
 */
final class Reuse {
    private static final String CACHE = "org.pilot.PilotCache";
    private static final RefType STRING = RefType.v("java.lang.String");
    private static final RefType STREAM = RefType.v("java.io.InputStream");

    private final Config config;
    /** The methods that were changed to look for a recorded result. */
    private final Set<SootMethod> split = new HashSet<>();

    Reuse(Config config) {
        this.config = config;
    }

    boolean isSplit(SootMethod m) {
        return split.contains(m);
    }

    /** @return the method that has the original body now, or null */
    SootMethod split(SootMethod m) {
        SootClass c = m.getDeclaringClass();
        Config.MethodRef ref = Config.find(config.reusable, c.getName(), m.getName());
        if (ref == null || (m.getModifiers() & Code.SYNTHETIC) != 0) {
            return null;
        }
        if (ref.argument == null || m.getReturnType() instanceof VoidType) {
            throw new IllegalArgumentException("reusable_results: " + ref.shortName() + " needs inputs and a result");
        }
        config.used(ref);
        split.add(m);

        SootMethod load = Code.newMethod(c, m.getName() + LOAD, m.getParameterTypes(), m.getReturnType(),
                Modifier.PRIVATE | Code.SYNTHETIC | m.getModifiers() & (Modifier.STATIC | Modifier.SYNCHRONIZED));
        load.setExceptions(m.getExceptions());
        load.setActiveBody(m.getActiveBody());
        m.setModifiers(m.getModifiers() & ~Modifier.SYNCHRONIZED);

        Code.Builder b = new Code.Builder(m);
        String[] inputs = ref.argument.split("\\+");
        Local array = b.let(ArrayType.v(Code.OBJECT, 1), J.newNewArrayExpr(Code.OBJECT, IntConstant.v(inputs.length)));
        for (int i = 0; i < inputs.length; i++) {
            b.set(J.newArrayRef(array, IntConstant.v(i)), input(b, m, inputs[i].trim()));
        }
        Local key = b.let(STRING, Code.call(CACHE, "key", StringConstant.v(ref.shortName()), array));
        if (m.getReturnType() instanceof RefType && Code.isSubtype(m.getReturnType(), STREAM)) {
            transfer(b, m, load, key);
        } else {
            function(b, m, load, key);
        }
        return load;
    }

    private static final String LOAD = "$load";

    static boolean isLoad(SootMethod m) {
        return m.getName().endsWith(LOAD) && (m.getModifiers() & Code.SYNTHETIC) != 0;
    }

    /** The name of a method in the execution tree. */
    static String stepName(SootMethod m) {
        String name = m.getName();
        return m.getDeclaringClass().getShortName() + "."
                + (isLoad(m) ? name.substring(0, name.length() - LOAD.length()) : name);
    }

    private static void transfer(Code.Builder b, SootMethod m, SootMethod load, Local key) {
        RefType type = (RefType) m.getReturnType();
        Unit miss = J.newNopStmt();
        Local cached = b.let(STREAM, Code.call(CACHE, "open", key, StringConstant.v(stepName(m))));
        b.add(J.newIfStmt(J.newEqExpr(cached, NullConstant.v()), miss));
        b.add(J.newReturnStmt(as(b, type, cached)));
        b.add(miss);
        Local result = b.let(type, Code.callDirect(load, b.self, b.params));
        Local recorded = b.let(STREAM, Code.call(CACHE, "record", key, result));
        Unit plain = J.newReturnStmt(result);
        b.add(J.newIfStmt(J.newEqExpr(recorded, result), plain));
        b.add(J.newReturnStmt(as(b, type, recorded)));
        b.add(plain);
    }

    /** Wraps the stream in the return type of the method, which must have a constructor for it. */
    private static Local as(Code.Builder b, RefType type, Local stream) {
        if (type.equals(STREAM)) {
            return stream;
        }
        SootMethod init = Code.cls(type.getClassName()).getMethodUnsafe("<init>",
                Collections.singletonList(STREAM), VoidType.v());
        if (init == null) {
            throw new IllegalArgumentException("reusable_results: " + type + " cannot wrap a stream");
        }
        Local wrapper = b.let(type, J.newNewExpr(type));
        b.call(J.newSpecialInvokeExpr(wrapper, init.makeRef(), Collections.singletonList(stream)));
        return wrapper;
    }

    private static void function(Code.Builder b, SootMethod m, SootMethod load, Local key) {
        Type type = m.getReturnType();
        Unit miss = J.newNopStmt();
        Value self = b.self == null ? NullConstant.v() : b.self;
        Local cached = b.let(Code.OBJECT, Code.call(CACHE, "lookup", key, StringConstant.v(stepName(m)), self));
        b.add(J.newIfStmt(J.newEqExpr(cached, NullConstant.v()), miss));
        if (type instanceof PrimType) {
            RefType boxed = ((PrimType) type).boxedType();
            Local value = b.let(boxed, J.newCastExpr(cached, boxed));
            b.add(J.newReturnStmt(b.let(type, J.newVirtualInvokeExpr(value, Scene.v().makeMethodRef(
                    boxed.getSootClass(), type + "Value", Collections.emptyList(), type, false)))));
        } else {
            b.add(J.newReturnStmt(b.let(type, J.newCastExpr(cached, type))));
        }
        b.add(miss);
        Local call = b.let(RefType.v("org.pilot.CallResult"), Code.call(CACHE, "start", key, self));
        Local result = b.let(type, Code.callDirect(load, b.self, b.params));
        b.call(Code.call(CACHE, "store", key, call, box(b, result)));
        b.add(J.newReturnStmt(result));
    }

    // ---- inputs ----

    private static Value input(Code.Builder b, SootMethod m, String input) {
        String[] path = input.split("\\.");
        int next = 0;
        Local v;
        if (path[0].equals("new") && path.length > 1) {
            SootField f = constructorArgument(m.getDeclaringClass(), Integer.parseInt(path[1]));
            v = b.let(f.getType(), J.newInstanceFieldRef(b.self, f.makeRef()));
            next = 2;
        } else if (path[0].matches("\\d+")) {
            v = b.params.get(Integer.parseInt(path[0]));
            next = 1;
        } else {
            SootField f = m.getDeclaringClass().getFieldByNameUnsafe(path[0]);
            if (f == null || m.isStatic() && !f.isStatic()) {
                throw new IllegalArgumentException("reusable_results: no input " + input + " in " + m);
            }
            v = b.let(f.getType(), f.isStatic() ? J.newStaticFieldRef(f.makeRef())
                    : J.newInstanceFieldRef(b.self, f.makeRef()));
            next = 1;
        }
        v = box(b, v);
        for (; next < path.length; next++) {
            v = b.let(Code.OBJECT, Code.call(CACHE, "part", v, StringConstant.v(path[next])));
        }
        return v;
    }

    private static Local box(Code.Builder b, Local v) {
        if (!(v.getType() instanceof PrimType)) {
            return v;
        }
        RefType boxed = ((PrimType) v.getType()).boxedType();
        return b.let(boxed, J.newStaticInvokeExpr(Scene.v().makeMethodRef(boxed.getSootClass(), "valueOf",
                Collections.singletonList(v.getType()), boxed, true), v));
    }

    /** A new field in which the constructors keep one of their arguments. */
    private static SootField constructorArgument(SootClass c, int declared) {
        // javac passes the outer object to the constructor of an inner class as the first argument.
        int index = declared;
        for (SootField f : c.getFields()) {
            if (f.getName().startsWith("this$")) {
                index++;
            }
        }
        String name = "constructorArgument$" + index;
        SootField f = c.getFieldByNameUnsafe(name);
        if (f != null) {
            return f;
        }
        for (SootMethod init : c.getMethods()) {
            if (!init.isConstructor() || init.getParameterCount() <= index) {
                continue;
            }
            Type type = init.getParameterType(index);
            if (f == null) {
                f = Scene.v().makeSootField(name, type, Modifier.PRIVATE);
                c.addField(f);
            } else if (!f.getType().equals(type)) {
                throw new IllegalArgumentException("reusable_results: the constructors of " + c + " differ");
            }
            Body body = init.retrieveActiveBody();
            Unit superCall = superCall(body);
            if (superCall != null) {
                body.getUnits().insertAfter(J.newAssignStmt(
                        J.newInstanceFieldRef(body.getThisLocal(), f.makeRef()), body.getParameterLocal(index)), superCall);
            }
        }
        if (f == null) {
            throw new IllegalArgumentException("reusable_results: no constructor of " + c + " has argument " + declared);
        }
        return f;
    }

    /** Null for a constructor that calls another one of its class. */
    private static Unit superCall(Body b) {
        for (Unit u : b.getUnits()) {
            if (u instanceof InvokeStmt && ((InvokeStmt) u).getInvokeExpr() instanceof SpecialInvokeExpr) {
                SpecialInvokeExpr e = (SpecialInvokeExpr) ((InvokeStmt) u).getInvokeExpr();
                if (e.getBase().equals(b.getThisLocal()) && e.getMethodRef().name().equals("<init>")) {
                    return e.getMethodRef().declaringClass().equals(b.getMethod().getDeclaringClass()) ? null : u;
                }
            }
        }
        return null;
    }
}
