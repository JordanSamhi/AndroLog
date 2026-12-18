package com.jordansamhi.androlog;

import soot.Scene;
import soot.SootClass;

/** Supply exception hierarchies without making Soot parse the host JDK's class-file version. */
public final class SootTestTypes {
    private SootTestTypes() { }

    public static void addBasicClasses() {
        for (String name : Scene.v().getBasicClasses()) {
            if (!name.startsWith("java.")) continue;
            try {
                hierarchy(Class.forName(name, false, SootTestTypes.class.getClassLoader()));
            } catch (ClassNotFoundException ignored) {
                // Optional platform-specific class.
            }
        }
    }

    private static SootClass hierarchy(Class<?> type) {
        SootClass existing = Scene.v().getSootClassUnsafe(type.getName(), false);
        if (existing != null) return existing;
        SootClass created = new SootClass(type.getName(), type.getModifiers());
        Scene.v().addClass(created);
        if (type.getSuperclass() != null) created.setSuperclass(hierarchy(type.getSuperclass()));
        return created;
    }
}
