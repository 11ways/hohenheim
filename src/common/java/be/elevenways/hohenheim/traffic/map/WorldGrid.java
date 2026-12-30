package be.elevenways.hohenheim.traffic.map;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Base64;
import java.util.List;

/**
 * The world as cells of a flat Mercator grid, a country in each, and where a point of the earth stands on it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WorldGrid {

    /** The grid the cells were made for (the server's WorldMapReads): its cells, its left meridian, its outer parallels. */
    public static final int COLUMNS = 360;
    public static final int ROWS = 186;
    static final double WEST = -169;
    static final double NORTH = 76;
    static final double SOUTH = -55;

    /** How much wider the map is than high. */
    static final float ASPECT = (float) COLUMNS / ROWS;

    private static final double TOP = mercator(NORTH);
    private static final double BOTTOM = mercator(SOUTH);

    private final byte[] cells = new byte[COLUMNS * ROWS];

    /** @param packed the cells of {@link WorldMapView#cells} */
    WorldGrid(@NonNull String packed) {
        byte[] runs = Base64.getDecoder().decode(packed);
        int at = 0;
        for (int i = 0; i + 1 < runs.length; i += 2) {
            for (int left = runs[i + 1] & 0xFF; left > 0 && at < this.cells.length; left--) {
                this.cells[at++] = runs[i];
            }
        }
    }

    /**
     * @param across a share of the map's width; @param down a share of its height
     * @return the number of the country there, from 1; 0 for the sea and past the map
     */
    int at(double across, double down) {
        int column = (int) Math.floor(across * COLUMNS);
        int row = (int) Math.floor(down * ROWS);
        return column < 0 || row < 0 || column >= COLUMNS || row >= ROWS ? 0
            : this.cells[row * COLUMNS + column] & 0xFF;
    }

    static float across(double longitude) {
        double turned = (longitude - WEST) % 360;
        return (float) ((turned < 0 ? turned + 360 : turned) / 360);
    }

    static float down(double latitude) {
        return (float) ((TOP - mercator(Math.max(SOUTH, Math.min(NORTH, latitude)))) / (TOP - BOTTOM));
    }

    private static double mercator(double latitude) {
        return Math.log(Math.tan(Math.PI / 4 + latitude * Math.PI / 360));
    }

    /** @return the number of a country's cells by its place's place in the list */
    static int numberOf(@NonNull List<WorldMapView.Place> places, @NonNull String code) {
        for (int i = 0; i < places.size(); i++) {
            if (places.get(i).code().equals(code)) {
                return i + 1;
            }
        }
        return 0;
    }
}
