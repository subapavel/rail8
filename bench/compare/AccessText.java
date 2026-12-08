/** Prints the access part of this checkout's authentication statement, for bench/compare/statements.sh. */
public class AccessText {
    public static void main(String[] args) {
        System.out.println(dev.rail8.runtime.access.PgAccess.ACCESS);
    }
}
