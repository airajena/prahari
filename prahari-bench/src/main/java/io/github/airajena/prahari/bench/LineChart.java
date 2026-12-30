package io.github.airajena.prahari.bench;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** A small SVG line chart with latencies in microseconds on a logarithmic axis. */
record LineChart(String title, String xTitle, List<Line> lines) {

    private static final String[] COLORS = {"#257de0", "#f47230", "#00b894", "#f2a600", "#ee7fac", "#008a17"};
    private static final int LEFT = 64;
    private static final int RIGHT = 570;
    private static final int TOP = 56;
    private static final int BOTTOM = 330;

    LineChart {
        if (lines.size() > COLORS.length) {
            throw new IllegalArgumentException("no more than " + COLORS.length + " lines can be told apart");
        }
    }

    record Line(String name, double[] x, double[] micros) {

        static Line of(String name, List<double[]> points) {
            return new Line(
                    name,
                    points.stream().mapToDouble(p -> p[0]).toArray(),
                    points.stream().mapToDouble(p -> p[1]).toArray());
        }
    }

    /** @param places names for x = 0, 1, 2, …, or {@code null} for a numeric axis */
    String svg(List<String> places) {
        double low = Double.MAX_VALUE;
        double high = 0;
        double end = places == null ? 1 : places.size() - 1;
        for (Line line : lines) {
            for (int i = 0; i < line.x.length; i++) {
                low = Math.min(low, Math.max(1, line.micros[i]));
                high = Math.max(high, line.micros[i]);
                end = Math.max(end, line.x[i]);
            }
        }
        double from = Math.floor(Math.log10(low));
        double to = Math.max(from + 1, Math.ceil(Math.log10(high)));

        StringBuilder svg = new StringBuilder();
        add(
                svg,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d 384\" width=\"%d\" "
                        + "font-family=\"system-ui, sans-serif\" font-size=\"12\" fill=\"#666666\">",
                width(),
                width());
        add(svg, "<rect width=\"100%%\" height=\"100%%\" fill=\"#ffffff\"/>");
        add(svg, "<text x=\"16\" y=\"28\" font-size=\"15\" font-weight=\"600\" fill=\"#191919\">%s</text>", title);
        for (double power = from; power <= to; power++) {
            double y = y(Math.pow(10, power), from, to);
            add(svg, "<line x1=\"%d\" x2=\"%d\" y1=\"%.1f\" y2=\"%.1f\" stroke=\"#e6e6e6\"/>", LEFT, RIGHT, y, y);
            add(svg, "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\">%s</text>", LEFT - 8, y + 4, tick(power));
        }
        if (places != null) {
            for (int i = 0; i < places.size(); i++) {
                label(svg, x(i, end), places.get(i));
            }
        } else {
            for (int i = 0; i <= end; i += end > 40 ? 10 : 5) {
                label(svg, x(i, end), Integer.toString(i));
            }
        }
        add(
                svg,
                "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s</text>",
                (LEFT + RIGHT) / 2.0,
                BOTTOM + 42,
                xTitle);

        for (int n = 0; n < lines.size(); n++) {
            Line line = lines.get(n);
            StringBuilder path = new StringBuilder();
            for (int i = 0; i < line.x.length; i++) {
                add(path, "%s%.1f %.1f", i == 0 ? "M" : "L", x(line.x[i], end), y(line.micros[i], from, to));
            }
            add(
                    svg,
                    "<path d=\"%s\" fill=\"none\" stroke=\"%s\" stroke-width=\"2\" stroke-linejoin=\"round\" "
                            + "stroke-linecap=\"round\"/>",
                    path,
                    COLORS[n]);
            for (int i = 0; places != null && i < line.x.length; i++) {
                add(
                        svg,
                        "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"4\" fill=\"%s\" stroke=\"#ffffff\" stroke-width=\"2\"/>",
                        x(line.x[i], end),
                        y(line.micros[i], from, to),
                        COLORS[n]);
            }
        }
        names(svg, from, to);
        return svg.append("</svg>\n").toString();
    }

    /** Wider for long names, or they would be cut off at the edge. A letter takes about 6.5 of the 12 pixels. */
    private int width() {
        int letters = 0;
        for (int n = 0; n < lines.size(); n++) {
            letters = Math.max(letters, (lines.get(n).name + " " + Report.micros(last(n))).length());
        }
        return Math.max(760, RIGHT + 26 + (int) (letters * 6.5));
    }

    /** Name and last value beside the end of each line, moved apart where lines end close together. */
    private void names(StringBuilder svg, double from, double to) {
        List<Integer> order = new ArrayList<>();
        for (int n = 0; n < lines.size(); n++) {
            order.add(n);
        }
        order.sort(Comparator.comparingDouble(n -> y(last(n), from, to)));
        double[] at = new double[lines.size()];
        double free = TOP - 8;
        for (int n : order) {
            at[n] = Math.max(free, y(last(n), from, to));
            free = at[n] + 17;
        }
        double tooLow = Math.max(0, free - 17 - BOTTOM);
        for (int n : order) {
            double y = at[n] - tooLow;
            add(svg, "<circle cx=\"%d\" cy=\"%.1f\" r=\"4\" fill=\"%s\"/>", RIGHT + 16, y, COLORS[n]);
            add(
                    svg,
                    "<text x=\"%d\" y=\"%.1f\"><tspan fill=\"#191919\">%s</tspan> %s</text>",
                    RIGHT + 26,
                    y + 4,
                    lines.get(n).name,
                    Report.micros(last(n)));
        }
    }

    private double last(int n) {
        double[] values = lines.get(n).micros;
        return values[values.length - 1];
    }

    private static void label(StringBuilder svg, double x, String text) {
        add(svg, "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s</text>", x, BOTTOM + 20, text);
    }

    private static double x(double value, double end) {
        return LEFT + 12 + value / end * (RIGHT - LEFT - 24);
    }

    private static double y(double micros, double from, double to) {
        return BOTTOM - (Math.log10(Math.max(1, micros)) - from) / (to - from) * (BOTTOM - TOP);
    }

    private static String tick(double power) {
        return power < 3
                ? String.format(Locale.ROOT, "%.0f µs", Math.pow(10, power))
                : power < 6
                        ? String.format(Locale.ROOT, "%.0f ms", Math.pow(10, power - 3))
                        : String.format(Locale.ROOT, "%.0f s", Math.pow(10, power - 6));
    }

    private static void add(StringBuilder to, String format, Object... values) {
        to.append(String.format(Locale.ROOT, format, values));
    }
}
