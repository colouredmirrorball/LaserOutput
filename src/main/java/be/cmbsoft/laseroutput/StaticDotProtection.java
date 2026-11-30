package be.cmbsoft.laseroutput;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import be.cmbsoft.ilda.IldaPoint;

/**
 * Blanks lit points that are bunched up in one spot: a static dot, or a beam that dwells somewhere for too long.
 * <p>
 * An output sends every point of a frame for the same amount of time and repeats the frame until the next one
 * arrives, so the share of a frame's points that sit in one spot is the share of time the beam spends there. When
 * more than {@link #getMaxDwellFraction()} of all points in the frame are lit inside a small square, those points are
 * blanked. The rest of the frame is left alone.
 * <p>
 * The output space (-1 to 1 on both axes) is divided in cells of {@link #getCellSize()}. Every square of 2 x 2 cells
 * is checked, so a dot that happens to lie on the border between cells is still caught.
 */
public class StaticDotProtection
{
    public static final float DEFAULT_CELL_SIZE          = 0.02f;
    public static final float DEFAULT_MAX_DWELL_FRACTION = 0.1f;

    private volatile float cellSize         = DEFAULT_CELL_SIZE;
    private volatile float maxDwellFraction = DEFAULT_MAX_DWELL_FRACTION;

    /**
     * Blanks the lit points that are bunched up too much. Changes the points themselves, so only pass copies.
     *
     * @param points the points of one frame, as they're about to be sent
     * @return how many points were blanked
     */
    public int apply(List<IldaPoint> points)
    {
        int total = points.size();
        if (total == 0)
        {
            return 0;
        }
        float theCellSize = cellSize;
        float maxLit      = maxDwellFraction * total;

        // Lit points per cell
        Map<Long, Integer> litPerCell = new HashMap<>();
        for (IldaPoint point : points)
        {
            if (isLit(point))
            {
                litPerCell.merge(cellOf(point, theCellSize), 1, Integer::sum);
            }
        }
        if (litPerCell.isEmpty())
        {
            return 0;
        }

        // Every 2 x 2 square of cells that holds too many lit points; a square is named after its lower left cell
        Set<Long> hotCells = new HashSet<>();
        for (Long cell : litPerCell.keySet())
        {
            int cx = cellX(cell);
            int cy = cellY(cell);
            // The four squares this cell is part of
            for (int sx = cx - 1; sx <= cx; sx++)
            {
                for (int sy = cy - 1; sy <= cy; sy++)
                {
                    int lit = litPerCell.getOrDefault(key(sx, sy), 0) + litPerCell.getOrDefault(key(sx + 1, sy), 0)
                        + litPerCell.getOrDefault(key(sx, sy + 1), 0) + litPerCell.getOrDefault(key(sx + 1, sy + 1),
                        0);
                    if (lit > maxLit)
                    {
                        hotCells.add(key(sx, sy));
                        hotCells.add(key(sx + 1, sy));
                        hotCells.add(key(sx, sy + 1));
                        hotCells.add(key(sx + 1, sy + 1));
                    }
                }
            }
        }
        if (hotCells.isEmpty())
        {
            return 0;
        }

        int blanked = 0;
        for (IldaPoint point : points)
        {
            if (isLit(point) && hotCells.contains(cellOf(point, theCellSize)))
            {
                point.setBlanked(true);
                point.setColour(0, 0, 0);
                blanked++;
            }
        }
        return blanked;
    }

    private static boolean isLit(IldaPoint point)
    {
        return !point.isBlanked() && (point.getColour() & 0xffffff) != 0;
    }

    private static long cellOf(IldaPoint point, float cellSize)
    {
        return key((int) Math.floor(point.getX() / cellSize), (int) Math.floor(point.getY() / cellSize));
    }

    private static int cellX(long key)
    {
        return (int) (key >> 32);
    }

    private static int cellY(long key)
    {
        return (int) key;
    }

    private static long key(int x, int y)
    {
        return ((long) x << 32) | (y & 0xffffffffL);
    }

    /**
     * @return the width and height of a cell, in output coordinates (the output goes from -1 to 1)
     */
    public float getCellSize()
    {
        return cellSize;
    }

    /**
     * @param cellSize the width and height of a cell, in output coordinates (the output goes from -1 to 1). Dots are
     *                 detected in squares of 2 x 2 cells.
     */
    public void setCellSize(float cellSize)
    {
        if (cellSize <= 0)
        {
            throw new IllegalArgumentException("The cell size must be positive");
        }
        this.cellSize = cellSize;
    }

    /**
     * @return the largest share of a frame's points (0 to 1) that may be lit in one spot
     */
    public float getMaxDwellFraction()
    {
        return maxDwellFraction;
    }

    /**
     * @param maxDwellFraction the largest share of a frame's points (0 to 1) that may be lit in one spot. More than
     *                         that, and they're blanked.
     */
    public void setMaxDwellFraction(float maxDwellFraction)
    {
        this.maxDwellFraction = Math.max(0f, Math.min(1f, maxDwellFraction));
    }

}
