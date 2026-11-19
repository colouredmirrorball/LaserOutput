package be.cmbsoft.laseroutput;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import be.cmbsoft.ilda.IldaPoint;
import be.cmbsoft.ilda.IldaRenderer;
import be.cmbsoft.ilda.OptimisationSettings;
import be.cmbsoft.ilda.Optimiser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the clipping step of the {@link Optimiser}. Convention: the blanked flag of a point tells whether the segment
 * <i>arriving</i> at that point is lit. When a lit segment crosses the clip bounds, the clipper inserts a blanked point
 * where the segment enters the canvas and a lit point where it leaves.
 * <p>
 * Unless stated otherwise, the default clip bounds [-1, 1] are used.
 */
class ClippingTest
{
    private static final float EPSILON = 1e-5f;

    // ---------------------------------------------------------------------------------------------------------------
    // Trivial cases
    // ---------------------------------------------------------------------------------------------------------------

    static Stream<Arguments> edgeCrossings()
    {
        return Stream.of(
            Arguments.of("left", -1.5f, 0.5f, -1f, 1f / 3),
            Arguments.of("top", 0.5f, 1.5f, 1f / 3, 1f),
            Arguments.of("right", 1.5f, 0.5f, 1f, 1f / 3),
            Arguments.of("bottom", 0.5f, -1.5f, 1f / 3, -1f));
    }

    @Test
    void emptySegmentStaysEmpty()
    {
        assertTrue(clip().isEmpty());
    }

    private static List<IldaPoint> clip(IldaPoint... points)
    {
        return new Optimiser(clipOnlySettings()).optimiseSegment(new ArrayList<>(Arrays.asList(points)));
    }

    /**
     * Settings with only clipping enabled, so the result of the clipping step can be inspected in isolation.
     */
    private static OptimisationSettings clipOnlySettings()
    {
        return new OptimisationSettings()
            .setClippingEnabled(true)
            .setInterpolateBlanked(false)
            .setInterpolateLit(false)
            .setBlankDwell(false);
    }

    @Test
    void singlePointInsideIsKept()
    {
        IldaPoint point = lit(-0.2f, 0.4f);

        List<IldaPoint> result = clip(point);

        assertEquals(1, result.size());
        assertSame(point, result.get(0));
    }

    private static IldaPoint lit(float x, float y)
    {
        return new IldaPoint(x, y, 0, 255, 255, 255, false);
    }

    @Test
    void singlePointOutsideIsRemoved()
    {
        assertTrue(clip(lit(-1.2f, 0.4f)).isEmpty());
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Single segments
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void pointsOnTheBoundaryCountAsInside()
    {
        List<IldaPoint> input = List.of(lit(-1, -1), lit(1, -1), lit(1, 1), lit(-1, 1), lit(-1, -1));

        List<IldaPoint> result = clip(input.toArray(new IldaPoint[0]));

        assertEquals(input, result);
    }

    @Test
    void pathFullyInsideIsLeftUntouched()
    {
        IldaPoint[] input = {lit(0, 0), lit(-0.25f, 0.25f), blanked(0.5f, 0.5f), lit(0.9f, -0.9f)};

        List<IldaPoint> result = clip(input);

        assertEquals(input.length, result.size());
        for (int i = 0; i < input.length; i++)
        {
            assertSame(input[i], result.get(i), "point " + i + " should be the original instance");
        }
    }

    private static IldaPoint blanked(float x, float y)
    {
        return new IldaPoint(x, y, 0, 255, 255, 255, true);
    }

    @Test
    void clippingDisabledKeepsPointsOutsideCanvas()
    {
        List<IldaPoint> points    = new ArrayList<>(List.of(lit(-1.2f, 0.4f), lit(-1.25f, 0.25f)));
        Optimiser       optimiser = new Optimiser(clipOnlySettings().setClippingEnabled(false));

        List<IldaPoint> result = optimiser.optimiseSegment(points);

        assertEquals(2, result.size());
    }

    @Test
    void invalidClipBoundsAreRejected()
    {
        Optimiser       optimiser = new Optimiser(clipOnlySettings().setClipBounds(new float[]{-1, 1, 1}));
        List<IldaPoint> points    = new ArrayList<>(List.of(lit(0, 0), lit(0.5f, 0.5f)));

        assertThrows(IllegalStateException.class, () -> optimiser.optimiseSegment(points));
    }

    @Test
    void segmentFromInsideToOutsideIsCutAtTheEdge()
    {
        List<IldaPoint> result = clip(lit(0, 0), lit(-1.25f, 0.25f));

        assertPoints(result,
            expectLit(0, 0),
            expectLit(-1, 0.2f));
    }

    private static void assertPoints(List<IldaPoint> actual, Expected... expected)
    {
        String description = "expected " + Arrays.toString(expected) + " but got " + describe(actual);
        assertEquals(expected.length, actual.size(), description);
        for (int i = 0; i < expected.length; i++)
        {
            IldaPoint point = actual.get(i);
            assertEquals(expected[i].x(), point.getX(), EPSILON, "x of point " + i + ": " + description);
            assertEquals(expected[i].y(), point.getY(), EPSILON, "y of point " + i + ": " + description);
            assertEquals(expected[i].blanked(), point.isBlanked(), "blanked of point " + i + ": " + description);
        }
    }

    private static Expected expectLit(float x, float y)
    {
        return new Expected(x, y, false);
    }

    private static String describe(List<IldaPoint> points)
    {
        return points.stream()
                     .map(p -> new Expected(p.getX(), p.getY(), p.isBlanked()).toString())
                     .toList()
                     .toString();
    }

    @Test
    void segmentFromOutsideToInsideStartsBlankedAtTheEdge()
    {
        List<IldaPoint> result = clip(lit(-1.2f, 0.4f), lit(-0.25f, 0.25f));

        // Line through both points crosses x = -1 at y = 0.4 - 0.15 * (0.2 / 0.95)
        assertPoints(result,
            expectBlanked(-1, 0.4f - 0.15f * 0.2f / 0.95f),
            expectLit(-0.25f, 0.25f));
    }

    private static Expected expectBlanked(float x, float y)
    {
        return new Expected(x, y, true);
    }

    @Test
    void segmentOutsideCanvasIsRemoved()
    {
        assertTrue(clip(lit(-1.2f, 0.4f), lit(-1.4f, 0.6f)).isEmpty());
    }

    @Test
    void segmentOutsideCanvasPointingTowardsItIsRemoved()
    {
        // The infinite line through these points crosses the canvas, but the segment itself doesn't
        assertTrue(clip(lit(-1.5f, 0), lit(-1.2f, 0)).isEmpty());
        assertTrue(clip(lit(-1.5f, 1.5f), lit(-1.1f, 1.1f)).isEmpty());
    }

    @Test
    void segmentWithBothEndsOutsideCrossingTheCanvasKeepsTheMiddlePart()
    {
        // y = x + 1.6 enters through the left edge and leaves through the top edge
        List<IldaPoint> result = clip(lit(-1.2f, 0.4f), lit(-0.4f, 1.2f));

        assertPoints(result,
            expectBlanked(-1, 0.6f),
            expectLit(-0.6f, 1));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Blanked segments: invisible, so they should never generate extra points
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void segmentCrossingTheCanvasVertically()
    {
        assertPoints(clip(lit(0.3f, 1.5f), lit(0.3f, -1.5f)),
            expectBlanked(0.3f, 1),
            expectLit(0.3f, -1));
    }

    @Test
    void segmentCrossingTheCanvasHorizontally()
    {
        assertPoints(clip(lit(1.5f, -0.7f), lit(-1.5f, -0.7f)),
            expectBlanked(1, -0.7f),
            expectLit(-1, -0.7f));
    }

    @Test
    void segmentCrossingTheCanvasDiagonallyThroughTwoCorners()
    {
        // Each intersection with the boundary lies on two edges at once
        assertPoints(clip(lit(-1.5f, -1.5f), lit(1.5f, 1.5f)),
            expectBlanked(-1, -1),
            expectLit(1, 1));
    }

    @Test
    void segmentRunningAlongAnEdgeIsKept()
    {
        assertPoints(clip(lit(-1.5f, 1), lit(1.5f, 1)),
            expectBlanked(-1, 1),
            expectLit(1, 1));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Properties of the generated points
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void segmentOnlyTouchingACornerIsRemoved()
    {
        // x + y = 2 only touches the canvas in (1, 1): there is no visible line to draw
        assertTrue(clip(lit(0.5f, 1.5f), lit(1.5f, 0.5f)).isEmpty());
    }

    @Test
    void leavingFromAPointOnTheEdgeDoesNotDuplicateThatPoint()
    {
        IldaPoint onEdge = lit(-1, 0);

        List<IldaPoint> result = clip(onEdge, lit(-1.5f, 0));

        assertEquals(List.of(onEdge), result);
    }

    @ParameterizedTest(name = "enter through {0} edge")
    @MethodSource("edgeCrossings")
    void enteringThroughEachEdge(String edge, float outX, float outY, float edgeX, float edgeY)
    {
        assertPoints(clip(lit(outX, outY), lit(0, 0)),
            expectBlanked(edgeX, edgeY),
            expectLit(0, 0));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Longer paths
    // ---------------------------------------------------------------------------------------------------------------

    @ParameterizedTest(name = "leave through {0} edge")
    @MethodSource("edgeCrossings")
    void leavingThroughEachEdge(String edge, float outX, float outY, float edgeX, float edgeY)
    {
        assertPoints(clip(lit(0, 0), lit(outX, outY)),
            expectLit(0, 0),
            expectLit(edgeX, edgeY));
    }

    @Test
    void blankedSegmentCrossingTheCanvasAddsNoPoints()
    {
        assertTrue(clip(lit(-1.5f, 0), blanked(1.5f, 0)).isEmpty());
    }

    @Test
    void blankedDetourOutsideTheCanvasIsRemoved()
    {
        // inside -> (blanked) outside -> (blanked) inside: the out-of-bounds detour simply disappears
        List<IldaPoint> result = clip(lit(0, 0), blanked(1.5f, 0), blanked(0.5f, 0.5f), lit(0.5f, -0.5f));

        assertPoints(result,
            expectLit(0, 0),
            expectBlanked(0.5f, 0.5f),
            expectLit(0.5f, -0.5f));
    }

    @Test
    void blankedMoveOutsideFollowedByLitMoveBackIn()
    {
        List<IldaPoint> result = clip(lit(0, 0), blanked(1.5f, 0.5f), lit(0.5f, 0));

        assertPoints(result,
            expectLit(0, 0),
            expectBlanked(1, 0.25f),
            expectLit(0.5f, 0));
    }

    @Test
    void blankedPointsInsideTheCanvasAreKept()
    {
        IldaPoint last = blanked(0.5f, 0.5f);

        List<IldaPoint> result = clip(lit(0, 0), last);

        assertEquals(2, result.size());
        assertSame(last, result.get(1));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Interaction with the other optimisation steps
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void generatedPointsTakeTheColourOfTheSegmentEndPoint()
    {
        IldaPoint start = new IldaPoint(-1.5f, 0, 0, 255, 0, 0, false);
        IldaPoint end   = new IldaPoint(1.5f, 0, 0, 0, 0, 255, false);

        List<IldaPoint> result = clip(start, end);

        assertEquals(2, result.size());
        for (IldaPoint point : result)
        {
            assertEquals(end.getColour(), point.getColour());
        }
    }

    @Test
    void generatedPointsInterpolateZ()
    {
        IldaPoint start = new IldaPoint(-2, 0, 0, 255, 255, 255, false);
        IldaPoint end   = new IldaPoint(2, 0, 1, 255, 255, 255, false);

        List<IldaPoint> result = clip(start, end);

        assertEquals(2, result.size());
        assertEquals(0.25f, result.get(0).getZ(), EPSILON);
        assertEquals(0.75f, result.get(1).getZ(), EPSILON);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void customClipBounds()
    {
        OptimisationSettings settings = clipOnlySettings().setClipBounds(new float[]{-0.5f, 0.5f, 0.5f, -0.5f});
        List<IldaPoint>      points   = new ArrayList<>(List.of(lit(0, 0), lit(1, 0), lit(0, 0.25f), lit(0, 0.75f)));

        List<IldaPoint> result = new Optimiser(settings).optimiseSegment(points);

        assertPoints(result,
            expectLit(0, 0),
            expectLit(0.5f, 0),
            expectBlanked(0.5f, 0.125f),
            expectLit(0, 0.25f),
            expectLit(0, 0.5f));
    }

    @Test
    void diamondAroundTheCanvasOnlyKeepsTheCutCorners()
    {
        /*
        A diamond with its vertices just outside the canvas, so each side cuts off a corner of the canvas,
        followed by a line from the top vertex to the center:
              o
             /_\
            /| |\
           o | | o
            \|_|/
             \ /
              o
         */
        List<IldaPoint> result = clip(
            lit(0, 1.25f),
            lit(1.25f, 0),
            lit(0, -1.25f),
            lit(-1.25f, 0),
            lit(0, 1.25f),
            lit(0, 0));

        assertPoints(result,
            expectBlanked(0.25f, 1), expectLit(1, 0.25f),
            expectBlanked(1, -0.25f), expectLit(0.25f, -1),
            expectBlanked(-0.25f, -1), expectLit(-1, -0.25f),
            expectBlanked(-1, 0.25f), expectLit(-0.25f, 1),
            expectBlanked(0, 1), expectLit(0, 0));
    }

    @Test
    void pathLeavingAndReenteringTheCanvas()
    {
        List<IldaPoint> result = clip(
            lit(0, 0),
            lit(-0.25f, 0.25f),
            lit(-1.25f, 0),     // leaves through the left edge
            lit(0.5f, -1.25f),  // outside, but the segment cuts the bottom left corner
            lit(1, -1.25f),     // stays outside
            lit(0.25f, -0.25f)  // comes back through the bottom edge
        );

        assertPoints(result,
            expectLit(0, 0),
            expectLit(-0.25f, 0.25f),
            expectLit(-1, 0.0625f),
            expectBlanked(-1, -1.25f / 7),
            expectLit(0.15f, -1),
            expectBlanked(0.8125f, -1),
            expectLit(0.25f, -0.25f));
    }

    @Test
    void circleLargerThanTheCanvasIsCutIntoFourArcs()
    {
        // Don't let the renderer optimise (and thus already clip) the frame, we want the raw circle here
        List<IldaPoint> points = renderOversizedCircle(false);
        assertTrue(points.stream().anyMatch(p -> Math.abs(p.getX()) > 1), "circle should stick out of the canvas");

        List<IldaPoint> result = clip(points.toArray(new IldaPoint[0]));

        assertFalse(result.isEmpty());
        for (IldaPoint point : result)
        {
            assertInCanvas(point);
        }
        List<IldaPoint> blankedPoints = result.stream().filter(IldaPoint::isBlanked).toList();
        assertEquals(4, blankedPoints.size(), "Each arc should start with a single blanked point");
        for (IldaPoint point : blankedPoints)
        {
            assertTrue(isOnBoundary(point), "Arcs should start on the boundary: " + point.getPosition());
        }
        assertEquals(8, result.stream().filter(ClippingTest::isOnBoundary).count(),
            "Each arc should start and end on the boundary");
    }

    /**
     * Renders a circle with radius 1.2 in normalised coordinates: it sticks out on each side of the canvas.
     */
    private static List<IldaPoint> renderOversizedCircle(boolean optimise)
    {
        IldaRenderer renderer = new IldaRenderer(null, 200, 200);
        renderer.setOptimise(optimise);
        renderer.beginDraw();
        renderer.stroke(255);
        renderer.ellipse(100, 100, 240, 240);
        renderer.endDraw();
        return renderer.getCurrentFrame().getPoints();
    }

    private static void assertInCanvas(IldaPoint point)
    {
        assertTrue(point.getX() >= -1 && point.getX() <= 1 && point.getY() >= -1 && point.getY() <= 1,
            "Point outside canvas: " + point.getPosition());
    }

    private static boolean isOnBoundary(IldaPoint point)
    {
        return Math.abs(Math.abs(point.getX()) - 1) < EPSILON || Math.abs(Math.abs(point.getY()) - 1) < EPSILON;
    }

    @Test
    void rendererWithDefaultOptimisationKeepsCircleInsideTheCanvas()
    {
        List<IldaPoint> points = renderOversizedCircle(true);

        assertTrue(points.stream().anyMatch(p -> !p.isBlanked()));
        for (IldaPoint point : points)
        {
            assertInCanvas(point);
        }
    }

    @Test
    void singlePointSurvivesBlankDwell()
    {
        IldaPoint            point    = lit(-0.2f, 0.4f);
        OptimisationSettings settings = clipOnlySettings().setBlankDwell(true).setBlankDwellAmount(3);

        List<IldaPoint> result = new Optimiser(settings).optimiseSegment(new ArrayList<>(List.of(point)));

        assertPoints(result,
            expectBlanked(-0.2f, 0.4f),
            expectBlanked(-0.2f, 0.4f),
            expectBlanked(-0.2f, 0.4f),
            expectLit(-0.2f, 0.4f));
    }

    @Test
    void interpolatedPointsStayInsideTheCanvas()
    {
        OptimisationSettings settings = clipOnlySettings()
            .setInterpolateLit(true)
            .setInterpolateBlanked(true)
            .setMaxDistLit(0.05f)
            .setMaxDistBlank(0.05f);
        List<IldaPoint> points = new ArrayList<>(List.of(lit(-1.5f, -0.3f), lit(1.5f, 0.4f), lit(0, 1.5f)));

        List<IldaPoint> result = new Optimiser(settings).optimiseSegment(points);

        assertTrue(result.size() > 10, "Expected interpolated points, got " + result.size());
        for (IldaPoint point : result)
        {
            assertInCanvas(point);
        }
    }

    private record Expected(float x, float y, boolean blanked)
    {
        @Override
        public @NotNull String toString()
        {
            return (blanked ? "blanked" : "lit") + "(" + x + ", " + y + ")";
        }

    }

}
