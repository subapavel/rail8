/*
 * Translated from FreeBSD's msun (https://github.com/freebsd/freebsd-src), revision
 * 9a6e1be71bf3a628b1cec4afbf7cd1b66b4c86c8: lgamma_r and sin_pi in lib/msun/src/e_lgamma_r.c, __kernel_sin in
 * lib/msun/src/k_sin.c and __kernel_cos in lib/msun/src/k_cos.c, with the coefficients they use. Each file's notice:
 *
 * ====================================================
 * Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
 *
 * Developed at SunSoft, a Sun Microsystems, Inc. business.
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 *
 * The notice ships in the jq-core jar as META-INF/NOTICE-sunpro.
 */
package dev.rail8.jq.internal.op;

/**
 * {@code lgamma}, the logarithm of the absolute value of the gamma function, and {@code lgamma_r}, which also gives
 * the sign of gamma, as fdlibm computes them. Below 2 it is a polynomial or rational approximation around 1, around
 * the minimum at 1.4616 or around 2, less log(x) below 0.9; up to 8 the same on the fractional part, plus the log of
 * the product that reduces x to it; up to 2^56 Stirling's series; beyond that x (log(x) - 1). For a negative x it is
 * log(pi / |x sin(pi x)|) less the value at -x. A pole, 0 or a negative integer, gives +inf.
 */
final class Lgamma {
  private static final double PI = 3.14159265358979311600e+00;

  private static final double A0 = 7.72156649015328655494e-02;
  private static final double A1 = 3.22467033424113591611e-01;
  private static final double A2 = 6.73523010531292681824e-02;
  private static final double A3 = 2.05808084325167332806e-02;
  private static final double A4 = 7.38555086081402883957e-03;
  private static final double A5 = 2.89051383673415629091e-03;
  private static final double A6 = 1.19270763183362067845e-03;
  private static final double A7 = 5.10069792153511336608e-04;
  private static final double A8 = 2.20862790713908385557e-04;
  private static final double A9 = 1.08011567247583939954e-04;
  private static final double A10 = 2.52144565451257326939e-05;
  private static final double A11 = 4.48640949618915160150e-05;
  private static final double TC = 1.46163214496836224576e+00;
  private static final double TF = -1.21486290535849611461e-01;
  private static final double TT = -3.63867699703950536541e-18;
  private static final double T0 = 4.83836122723810047042e-01;
  private static final double T1 = -1.47587722994593911752e-01;
  private static final double T2 = 6.46249402391333854778e-02;
  private static final double T3 = -3.27885410759859649565e-02;
  private static final double T4 = 1.79706750811820387126e-02;
  private static final double T5 = -1.03142241298341437450e-02;
  private static final double T6 = 6.10053870246291332635e-03;
  private static final double T7 = -3.68452016781138256760e-03;
  private static final double T8 = 2.25964780900612472250e-03;
  private static final double T9 = -1.40346469989232843813e-03;
  private static final double T10 = 8.81081882437654011382e-04;
  private static final double T11 = -5.38595305356740546715e-04;
  private static final double T12 = 3.15632070903625950361e-04;
  private static final double T13 = -3.12754168375120860518e-04;
  private static final double T14 = 3.35529192635519073543e-04;
  private static final double U0 = -7.72156649015328655494e-02;
  private static final double U1 = 6.32827064025093366517e-01;
  private static final double U2 = 1.45492250137234768737e+00;
  private static final double U3 = 9.77717527963372745603e-01;
  private static final double U4 = 2.28963728064692451092e-01;
  private static final double U5 = 1.33810918536787660377e-02;
  private static final double V1 = 2.45597793713041134822e+00;
  private static final double V2 = 2.12848976379893395361e+00;
  private static final double V3 = 7.69285150456672783825e-01;
  private static final double V4 = 1.04222645593369134254e-01;
  private static final double V5 = 3.21709242282423911810e-03;
  private static final double S0 = -7.72156649015328655494e-02;
  private static final double S1 = 2.14982415960608852501e-01;
  private static final double S2 = 3.25778796408930981787e-01;
  private static final double S3 = 1.46350472652464452805e-01;
  private static final double S4 = 2.66422703033638609560e-02;
  private static final double S5 = 1.84028451407337715652e-03;
  private static final double S6 = 3.19475326584100867617e-05;
  private static final double R1 = 1.39200533467621045958e+00;
  private static final double R2 = 7.21935547567138069525e-01;
  private static final double R3 = 1.71933865632803078993e-01;
  private static final double R4 = 1.86459191715652901344e-02;
  private static final double R5 = 7.77942496381893596434e-04;
  private static final double R6 = 7.32668430744625636189e-06;
  private static final double W0 = 4.18938533204672725052e-01;
  private static final double W1 = 8.33333333333329678849e-02;
  private static final double W2 = -2.77777777728775536470e-03;
  private static final double W3 = 7.93650558643019558500e-04;
  private static final double W4 = -5.95187557450339963135e-04;
  private static final double W5 = 8.36339918996282139126e-04;
  private static final double W6 = -1.63092934096575273989e-03;

  // __kernel_sin's and __kernel_cos's polynomials on [-pi/4, pi/4].
  private static final double KS1 = -1.66666666666666324348e-01;
  private static final double KS2 = 8.33333333332248946124e-03;
  private static final double KS3 = -1.98412698298579493134e-04;
  private static final double KS4 = 2.75573137070700676789e-06;
  private static final double KS5 = -2.50507602534068634195e-08;
  private static final double KS6 = 1.58969099521155010221e-10;
  private static final double KC1 = 4.16666666666666019037e-02;
  private static final double KC2 = -1.38888888888741095749e-03;
  private static final double KC3 = 2.48015872894767294178e-05;
  private static final double KC4 = -2.75573143513906633035e-07;
  private static final double KC5 = 2.08757232129817482790e-09;
  private static final double KC6 = -1.13596475577881948265e-11;

  private Lgamma() {}

  /** {@code lgamma(x)}: log |gamma(x)|. */
  static double lgamma(double x) {
    int hx = Bessel.high(x);
    int lx = Bessel.low(x);
    int ix = hx & 0x7fffffff;
    if (ix >= 0x7ff00000) { // inf or NaN
      return x * x;
    }
    if (ix < 0x3c700000) { // |x| < 2^-56: -log(|x|)
      if ((ix | lx) == 0) {
        return Double.POSITIVE_INFINITY;
      }
      return -StrictMath.log(Math.abs(x));
    }
    double nadj = 0;
    if (hx < 0) {
      if (ix >= 0x43300000) { // |x| >= 2^52: a negative integer
        return Double.POSITIVE_INFINITY;
      }
      double t = sinPi(x);
      if (t == 0) { // a negative integer
        return Double.POSITIVE_INFINITY;
      }
      nadj = StrictMath.log(PI / Math.abs(t * x));
      x = -x;
    }
    double r;
    if ((((ix - 0x3ff00000) | lx) == 0) || (((ix - 0x40000000) | lx) == 0)) { // 1 and 2
      r = 0;
    } else if (ix < 0x40000000) { // x < 2
      double y;
      int i;
      if (ix <= 0x3feccccc) { // lgamma(x) = lgamma(x + 1) - log(x)
        r = -StrictMath.log(x);
        if (ix >= 0x3FE76944) {
          y = 1 - x;
          i = 0;
        } else if (ix >= 0x3FCDA661) {
          y = x - (TC - 1);
          i = 1;
        } else {
          y = x;
          i = 2;
        }
      } else {
        r = 0;
        if (ix >= 0x3FFBB4C3) { // [1.7316, 2]
          y = 2.0 - x;
          i = 0;
        } else if (ix >= 0x3FF3B4C4) { // [1.23, 1.73]
          y = x - TC;
          i = 1;
        } else {
          y = x - 1;
          i = 2;
        }
      }
      switch (i) {
        case 0 -> {
          double z = y * y;
          double p1 = A0 + z * (A2 + z * (A4 + z * (A6 + z * (A8 + z * A10))));
          double p2 = z * (A1 + z * (A3 + z * (A5 + z * (A7 + z * (A9 + z * A11)))));
          double p = y * p1 + p2;
          r += p - y / 2;
        }
        case 1 -> {
          double z = y * y;
          double w = z * y;
          double p1 = T0 + w * (T3 + w * (T6 + w * (T9 + w * T12)));
          double p2 = T1 + w * (T4 + w * (T7 + w * (T10 + w * T13)));
          double p3 = T2 + w * (T5 + w * (T8 + w * (T11 + w * T14)));
          double p = z * p1 - (TT - w * (p2 + y * p3));
          r += TF + p;
        }
        default -> {
          double p1 = y * (U0 + y * (U1 + y * (U2 + y * (U3 + y * (U4 + y * U5)))));
          double p2 = 1 + y * (V1 + y * (V2 + y * (V3 + y * (V4 + y * V5))));
          r += p1 / p2 - y / 2;
        }
      }
    } else if (ix < 0x40200000) { // x < 8
      int i = (int) x;
      double y = x - i;
      double p = y * (S0 + y * (S1 + y * (S2 + y * (S3 + y * (S4 + y * (S5 + y * S6))))));
      double q = 1 + y * (R1 + y * (R2 + y * (R3 + y * (R4 + y * (R5 + y * R6)))));
      r = y / 2 + p / q;
      double z = 1; // lgamma(1 + s) = log(s) + lgamma(s)
      if (i >= 3) {
        for (int k = i - 1; k >= 2; k--) {
          z *= y + k;
        }
        r += StrictMath.log(z);
      }
    } else if (ix < 0x43700000) { // 8 <= x < 2^56
      double t = StrictMath.log(x);
      double z = 1 / x;
      double y = z * z;
      double w = W0 + z * (W1 + y * (W2 + y * (W3 + y * (W4 + y * (W5 + y * W6)))));
      r = (x - 0.5) * (t - 1) + w;
    } else { // 2^56 <= x
      r = x * (StrictMath.log(x) - 1);
    }
    if (hx < 0) {
      r = nadj - r;
    }
    return r;
  }

  /** {@code lgamma_r(x)}: {@code [lgamma(x), the sign of gamma(x)]}, the sign 1 or -1. */
  static double[] lgammaR(double x) {
    return new double[] {lgamma(x), sign(x)};
  }

  /**
   * The sign lgamma_r gives for gamma(x): 1 for NaN, the infinities and the negative poles, the sign of x below 2^-56
   * and for a positive x, and the sign of sin(pi x) for any other negative x.
   */
  private static double sign(double x) {
    int hx = Bessel.high(x);
    int ix = hx & 0x7fffffff;
    if (ix >= 0x7ff00000) {
      return 1;
    }
    if (ix < 0x3c700000) {
      return hx < 0 ? -1 : 1;
    }
    if (hx < 0 && ix < 0x43300000 && sinPi(x) < 0) {
      return -1;
    }
    return 1;
  }

  /** sin(pi x) for a negative {@code x} above -2^52, reduced to an octant of [0, 2) for the kernels. */
  private static double sinPi(double x) {
    double y = -x;
    double z = (y + 0x1p52) - 0x1p52; // rint(y)
    if (z == y) {
      return 0;
    }
    double vz = y + 0x1p50;
    int n = Bessel.low(vz); // y rounded to a multiple of 0.25, in units of 0.25
    z = vz - 0x1p50;
    if (z > y) { // rounds down
      z -= 0.25;
      n--;
    }
    n &= 7; // the octant of y mod 2
    y = y - z + n * 0.25; // y mod 2
    y =
        switch (n) {
          case 0 -> kernelSin(PI * y, 0, false);
          case 1, 2 -> kernelCos(PI * (0.5 - y), 0);
          case 3, 4 -> kernelSin(PI * (1 - y), 0, false);
          case 5, 6 -> -kernelCos(PI * (y - 1.5), 0);
          default -> kernelSin(PI * (y - 2.0), 0, false);
        };
    return -y;
  }

  /**
   * fdlibm's sine on [-pi/4, pi/4] of {@code x + y}, {@code y} the tail of {@code x}, read only when {@code tail}; an
   * odd polynomial of degree 13.
   */
  static double kernelSin(double x, double y, boolean tail) {
    double z = x * x;
    double w = z * z;
    double r = KS2 + z * (KS3 + z * KS4) + z * w * (KS5 + z * KS6);
    double v = z * x;
    if (!tail) {
      return x + v * (KS1 + z * r);
    }
    return x - ((z * (0.5 * y - v * r) - y) - v * KS1);
  }

  /** fdlibm's cosine on [-pi/4, pi/4] of {@code x + y}, {@code y} the tail of {@code x}; an even polynomial of degree 14. */
  static double kernelCos(double x, double y) {
    double z = x * x;
    double w = z * z;
    double r = z * (KC1 + z * (KC2 + z * KC3)) + w * w * (KC4 + z * (KC5 + z * KC6));
    double hz = 0.5 * z;
    w = 1 - hz;
    return w + (((1 - w) - hz) + (z * r - x * y));
  }
}
