package sample.hello;

/** Says where a class of the plugin and the class of the IDE that it extends or implements come from. */
final class TypeWorld {
    static String describe(Object instance, Class<?> ideType) {
        Class<?> own = instance.getClass();
        return own.getName() + " of " + own.getClassLoader() + " is a " + ideType.getName() + " of " + ideType.getClassLoader() +
                        ": " + ideType.isInstance(instance);
    }
}
