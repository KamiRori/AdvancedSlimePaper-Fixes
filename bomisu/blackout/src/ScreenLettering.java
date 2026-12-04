package pl.bomisu.blackout;

import java.util.ArrayList;
import java.util.List;

/** Rectangles for the private sign, in the same billboard space as its backing. */
final class ScreenLettering {
    record Stroke(float x, float y, float width, float height) {}
    static final List<Stroke> STROKES = layout();

    private static List<Stroke> layout() {
        List<Stroke> result = new ArrayList<>();
        line(result, "BRAK PACZKI", 0.36f);
        line(result, "WLACZ TXT", 0.02f);
        line(result, "BOMISU.PL", -0.32f);
        return List.copyOf(result);
    }

    private static void line(List<Stroke> result, String text, float top) {
        final float pixel = 0.042f;
        int width = text.length() * 6 - 1;
        boolean[][] ink = new boolean[5][width];
        for (int i = 0; i < text.length(); i++) {
            String[] rows = (switch (text.charAt(i)) {
                case 'A' -> "01110 10001 11111 10001 10001";
                case 'B' -> "11110 10001 11110 10001 11110";
                case 'C' -> "01111 10000 10000 10000 01111";
                case 'I' -> "01110 00100 00100 00100 01110";
                case 'K' -> "10001 10010 11100 10010 10001";
                case 'L' -> "10000 10000 10000 10000 11111";
                case 'M' -> "10001 11011 10101 10001 10001";
                case 'O' -> "01110 10001 10001 10001 01110";
                case 'P' -> "11110 10001 11110 10000 10000";
                case 'R' -> "11110 10001 11110 10010 10001";
                case 'S' -> "01111 10000 01110 00001 11110";
                case 'T' -> "11111 00100 00100 00100 00100";
                case 'U' -> "10001 10001 10001 10001 01110";
                case 'W' -> "10001 10001 10101 11011 10001";
                case 'X' -> "10001 01010 00100 01010 10001";
                case 'Z' -> "11111 00010 00100 01000 11111";
                case '.' -> "00000 00000 00000 00000 00100";
                case ' ' -> "00000 00000 00000 00000 00000";
                default -> throw new IllegalArgumentException(text);
            }).split(" ");
            for (int y = 0; y < 5; y++)
                for (int x = 0; x < 5; x++) ink[y][6*i+x] = rows[y].charAt(x) == '1';
        }
        for (int y = 0; y < 5; y++) {
            for (int x = 0; x < width; x++) {
                if (!ink[y][x]) continue;
                int w = 1, h = 1;
                while (x+w < width && ink[y][x+w]) w++;
                outer: while (y+h < 5) {
                    for (int dx = 0; dx < w; dx++) if (!ink[y+h][x+dx]) break outer;
                    h++;
                }
                for (int dy = 0; dy < h; dy++) java.util.Arrays.fill(ink[y+dy], x, x+w, false);
                result.add(new Stroke((x + w/2f - width/2f)*pixel, top - (y + h/2f)*pixel, w*pixel, h*pixel));
            }
        }
    }
}
