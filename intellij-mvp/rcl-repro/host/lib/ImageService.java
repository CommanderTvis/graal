package lib;

/** In the image, but only ServiceLoader creates it. */
public class ImageService implements Service {
    @Override
    public String name() {
        return "image";
    }

    public static Class<?> type() {
        return ImageService.class;
    }
}
