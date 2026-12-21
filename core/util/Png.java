package core.util;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.imageio.ImageIO;

/** Tiny PNG writer for demos and the preview tool. Not used during world generation. */
public final class Png {
    private Png() {}

    /** @param rgb row-major 0xRRGGBB pixels, length w*h */
    public static void write(String path, int w, int h, int[] rgb) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, w, h, rgb, 0, w);
        File f = new File(path);
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        ImageIO.write(img, "png", f);
    }

    public static int rgb(double r, double g, double b) {
        int ri = (int) Noise.clamp(r * 255.0, 0, 255);
        int gi = (int) Noise.clamp(g * 255.0, 0, 255);
        int bi = (int) Noise.clamp(b * 255.0, 0, 255);
        return (ri << 16) | (gi << 8) | bi;
    }

    /** Multiplies a 0xRRGGBB colour by a brightness factor. */
    public static int shade(int rgb, double f) {
        return rgb(((rgb >> 16) & 255) / 255.0 * f, ((rgb >> 8) & 255) / 255.0 * f, (rgb & 255) / 255.0 * f);
    }

    public static int mix(int a, int b, double t) {
        double ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        double br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return rgb((ar + (br - ar) * t) / 255.0, (ag + (bg - ag) * t) / 255.0, (ab + (bb - ab) * t) / 255.0);
    }
}
