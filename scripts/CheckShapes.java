import com.dpl.navnotam.parse.GeometryBuilder;
import com.dpl.navnotam.parse.ParsedArea;

import java.util.ArrayList;
import java.util.List;

/**
 * Checks that warning texts become the right shapes. Run it after every change in the parse package:
 *
 *   java -cp target/classes scripts/CheckShapes.java        (after a build; on Linux the same)
 *
 * Each case is a text and what must come out of it: the kind of each shape and its number of corners. It ends with
 * exit code 1 when one is wrong. Add the text of any warning that was drawn wrongly, with what it should have been.
 */
public class CheckShapes {

    private static int wrong;
    private static int checked;

    public static void main(String[] args) {
        // ---- Areas ----
        shapes("DANGER AREA BOUNDED BY 14-49.15N 073-20.39E, 14-49.15N 073-40.00E, 14-30.00N 073-40.00E AND 14-30.00N 073-20.39E.", "POLYGON 4");
        shapes("FIRING IN AREA BOUNDED BY (1) 18-10N 070-10E (2) 18-10N 071-10E (3) 17-10N 071-10E (4) 17-10N 070-10E (5) 18-10N 070-10E.", "POLYGON 4");
        shapes("AREAS BOUNDED BY A. 10-00N 080-00E, 10-00N 081-00E, 09-00N 081-00E B. 12-00N 080-00E, 12-00N 081-00E, 11-00N 081-00E", "POLYGON 3", "POLYGON 3");
        // Corners given out of order still make an area whose sides do not cross.
        notCrossing("DANGER AREA BOUNDED BY 10-00N 080-00E, 11-00N 081-00E, 10-00N 081-00E, 11-00N 080-00E");
        // NOTAM notation without separators.
        shapes("FRNG PRACTICE WI AREA BOUNDED BY COORD: 114014N0924545E-113720N0924756E-113500N0924500E-113800N0924200E", "POLYGON 4");

        // ---- Circles ----
        shapes("UNSURVEYED DANGER WITHIN 5 MILES OF 15-30.5N 072-15.2E.", "CIRCLE 1");

        // ---- Lines ----
        shapes("CABLE OPERATIONS ALONG LINE JOINING 08-00N 076-00E, 08-30N 076-30E AND 09-00N 077-00E.", "LINE 3");

        // ---- Single positions ----
        shapes("MV ABUL KALAM AZAD REPORTED LOST ANCHOR IN APPROXIMATE POSITION 20-15.61N 086-50.45E", "POINT 1");

        // ---- Lists of rigs and vessels, one position each: never one area through all of them ----
        shapes("1. SAGAR JYOTI 20-54.94N 072-30.74E, SAGAR GAURAV 19-12.18N 071-04.36E, SAGAR UDAY 20-29.49N\n072-17.72E, ADMARINE 9 DEMOBILISED, ABAN IV 18-39.22N 070-58.86E, "
                + "JINDAL SUPREME 18-13.03N\n070-44.14E, FD-IX 18-29.86N 072-15.01E\n2. CANCEL NAVAREA VIII MSG 1118/26 AND 1131/26", "POINT 1", "POINT 1", "POINT 1", "POINT 1", "POINT 1", "POINT 1");
        shapes("1. RIG MOVE (.) SAGAR UDAY 20-44.33N 071-37.99E, ABAN IV 18-39.22N 070-58.86E, JINDAL SUPREME\n18-13.03N 070-44.14E, FD-IX 18-29.86N 072-15.01E\n2. CANCEL NAVAREA VIII MSG 1056/26",
                "POINT 1", "POINT 1", "POINT 1", "POINT 1");

        System.out.println(checked + " texts checked, " + wrong + " wrong");
        System.exit(wrong == 0 ? 0 : 1);
    }

    private static void shapes(String text, String... expected) {
        checked++;
        List<String> found = new ArrayList<>();
        for (ParsedArea area : GeometryBuilder.build(text)) {
            area.wkt();
            found.add(area.shape() + " " + area.vertices().size());
        }
        if (!found.equals(List.of(expected))) {
            wrong("expected " + List.of(expected) + " but it became " + found, text);
        }
    }

    private static void notCrossing(String text) {
        checked++;
        for (ParsedArea area : GeometryBuilder.build(text)) {
            List<double[]> p = area.vertices();
            for (int i = 0; i < p.size(); i++) {
                for (int j = i + 2; j < p.size(); j++) {
                    if ((j + 1) % p.size() != i && cross(p.get(i), p.get(i + 1), p.get(j), p.get((j + 1) % p.size()))) {
                        wrong("side " + (i + 1) + " crosses side " + (j + 1), text);
                        return;
                    }
                }
            }
        }
    }

    private static boolean cross(double[] a, double[] b, double[] c, double[] d) {
        return side(a, b, c) * side(a, b, d) < 0 && side(c, d, a) * side(c, d, b) < 0;
    }

    private static double side(double[] a, double[] b, double[] p) {
        return (b[1] - a[1]) * (p[0] - a[0]) - (b[0] - a[0]) * (p[1] - a[1]);
    }

    private static void wrong(String what, String text) {
        wrong++;
        System.out.println("WRONG: " + what + "\n   " + text.replace('\n', ' '));
    }
}
