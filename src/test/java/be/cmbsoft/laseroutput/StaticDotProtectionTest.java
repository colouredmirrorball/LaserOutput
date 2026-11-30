package be.cmbsoft.laseroutput;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import be.cmbsoft.ilda.IldaPoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticDotProtectionTest
{
    private final StaticDotProtection protection = new StaticDotProtection();

    @Test
    void blanksAFrameThatIsOnlyADot()
    {
        List<IldaPoint> points = new ArrayList<>();
        for (int i = 0; i < 100; i++)
        {
            points.add(lit(0.3f, -0.2f));
        }
        assertEquals(100, protection.apply(points));
        points.forEach(point -> assertTrue(point.isBlanked()));
    }

    private static IldaPoint lit(float x, float y)
    {
        return new IldaPoint(x, y, 0, 0, 255, 0, false);
    }

    @Test
    void leavesALineAlone()
    {
        List<IldaPoint> points = line(-0.8f, 0, 0.8f, 0, 200);
        assertEquals(0, protection.apply(points));
        points.forEach(point -> assertFalse(point.isBlanked()));
    }

    private static List<IldaPoint> line(float x1, float y1, float x2, float y2, int count)
    {
        List<IldaPoint> points = new ArrayList<>();
        for (int i = 0; i < count; i++)
        {
            float t = i / (float) (count - 1);
            points.add(lit(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t));
        }
        return points;
    }

    @Test
    void ignoresBlankedPoints()
    {
        // A line with lots of blanked points parked in one spot, as when the beam waits for the scanners
        List<IldaPoint> points = line(-0.8f, 0.5f, 0.8f, 0.5f, 200);
        for (int i = 0; i < 100; i++)
        {
            points.add(new IldaPoint(0, 0, 0, 0, 0, 0, true));
        }
        assertEquals(0, protection.apply(points));
    }

    @Test
    void blanksOnlyTheDotInAFrameWithOtherContent()
    {
        List<IldaPoint> points = line(-0.8f, 0.5f, 0.8f, 0.5f, 200);
        List<IldaPoint> dot    = new ArrayList<>();
        for (int i = 0; i < 50; i++)
        {
            dot.add(lit(-0.5f, -0.5f));
        }
        points.addAll(dot);
        assertEquals(50, protection.apply(points));
        dot.forEach(point -> assertTrue(point.isBlanked()));
        points.subList(0, 200).forEach(point -> assertFalse(point.isBlanked()));
    }

    @Test
    void catchesADotOnACellBorder()
    {
        // Half of the points on each side of the border between cells; each half alone stays under the limit
        float           border = protection.getCellSize() * 5;
        List<IldaPoint> points = line(-0.8f, 0.5f, 0.8f, 0.5f, 200);
        for (int i = 0; i < 15; i++)
        {
            points.add(lit(border - 0.001f, 0.001f));
            points.add(lit(border + 0.001f, -0.001f));
        }
        // 30 out of 230 points is 13 %, more than the 10 % allowed
        assertEquals(30, protection.apply(points));
    }

    @Test
    void allowsShortDwellsLikeCorners()
    {
        // A square with a few points dwelling in every corner, as the renderer makes them
        List<IldaPoint> points  = new ArrayList<>();
        float[][]       corners = {{-0.5f, -0.5f}, {0.5f, -0.5f}, {0.5f, 0.5f}, {-0.5f, 0.5f}};
        for (int c = 0; c < 4; c++)
        {
            float[] from = corners[c];
            float[] to   = corners[(c + 1) % 4];
            for (int i = 0; i < 5; i++)
            {
                points.add(lit(from[0], from[1]));
            }
            points.addAll(line(from[0], from[1], to[0], to[1], 50));
        }
        assertEquals(0, protection.apply(points));
    }

    @Test
    void outputBlanksStaticDotsByDefault()
    {
        RecordingOutput output = new RecordingOutput();
        assertTrue(output.hasOption(OutputOption.BLANK_STATIC_DOTS));
        List<IldaPoint> dot  = List.of(lit(0, 0), lit(0, 0), lit(0, 0));
        List<IldaPoint> sent = output.transform(dot);
        sent.forEach(point -> assertTrue(point.isBlanked()));
        assertEquals(3, output.getBlankedDotPointCount());
        // The frame itself is left alone
        dot.forEach(point -> assertFalse(point.isBlanked()));

        output.setOption(OutputOption.BLANK_STATIC_DOTS, false);
        output.transform(dot).forEach(point -> assertFalse(point.isBlanked()));
        assertEquals(0, output.getBlankedDotPointCount());
    }

    private static class RecordingOutput extends LaserOutput
    {
        @Override
        protected void projectImpl(List<IldaPoint> points)
        {
        }

        @Override
        public boolean isConnected()
        {
            return false;
        }

    }

}
