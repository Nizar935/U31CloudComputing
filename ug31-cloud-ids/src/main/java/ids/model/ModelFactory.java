package ids.model;

import java.util.function.Supplier;

public final class ModelFactory {
    private ModelFactory() {}

    /** "smile" = random forest (the real model); "centroid" = stand-in for smoke tests. */
    public static Supplier<Classifier> create(String name, int trees, long seed) {
        switch (name) {
            case "centroid":
                return CentroidClassifier::new;
            case "smile":
                return () -> {
                    try { // reflection so the rest of the project compiles without Smile on the classpath
                        return (Classifier) Class.forName("ids.model.SmileForest")
                                .getConstructor(int.class, long.class).newInstance(trees, seed);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Smile adapter not available on the classpath", e);
                    }
                };
            default:
                throw new IllegalArgumentException("Unknown model: " + name);
        }
    }
}
