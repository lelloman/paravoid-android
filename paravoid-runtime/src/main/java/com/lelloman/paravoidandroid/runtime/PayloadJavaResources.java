package com.lelloman.paravoidandroid.runtime;

import dalvik.system.PathClassLoader;
import java.io.File;

/**
 * The parent of the payload's DEX loader that serves the payload's Java resources
 * (java-resources.jar: service descriptors, properties, ...). Classes still come from the shell or
 * the DEX loader: the verified JAR holds no .class or .dex entries, so this loader defines none.
 *
 * It must be a plain PathClassLoader, not a custom ClassLoader. ART resolves classes natively
 * (ClassLinker::FindClassInBaseDexClassLoader) only while every loader up the chain is a
 * PathClassLoader, DexClassLoader, InMemoryDexClassLoader, DelegateLastClassLoader or the boot
 * loader; one custom loader in the chain sends every payload class lookup through Java
 * ClassLoader.loadClass, which creates and stack-walks a ClassNotFoundException at each level that
 * misses. On a slow device that is seconds of main-thread startup. A resource-only JAR on the path
 * of a PathClassLoader is ordinary (DexPathList keeps it as a resource element) and resource
 * lookup is unchanged: parent first, then the JAR.
 */
final class PayloadJavaResources {
    private PayloadJavaResources() {}

    static ClassLoader classLoader(ClassLoader parent, File archive) {
        return new PathClassLoader(archive.getPath(), parent);
    }
}
