/*
 * Translated from FreeBSD's msun (https://github.com/freebsd/freebsd-src), revision
 * 9a6e1be71bf3a628b1cec4afbf7cd1b66b4c86c8: j0, y0, pzero and qzero in lib/msun/src/e_j0.c, j1, y1, pone and qone in
 * lib/msun/src/e_j1.c, jn and yn in lib/msun/src/e_jn.c, with the coefficients they use. Each file's notice:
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

import dev.rail8.jq.query.run.RunState;

/**
 * The Bessel functions of the first kind, {@code j0}, {@code j1} and {@code jn}, and of the second kind, {@code y0},
 * {@code y1} and {@code yn}, as fdlibm computes them. Below 2 each is a rational approximation in x^2, the second kind
 * plus (2/pi) j(x) log(x); from 2 on, the asymptotic form sqrt(2/(pi x)) (P cos(x0) - Q sin(x0)), P and Q rational in
 * 1/x^2, x0 = x - pi/4 or x - 3pi/4, with sin and cos from {@code StrictMath}. {@code jn} and {@code yn} recur from
 * the orders 0 and 1, forward where that is stable, backward from a continued fraction otherwise; each of their loops
 * that grows with the order ticks once per 1 024 steps, so that the deadline and an interrupt reach a large order.
 *
 * <p>The order is C's {@code int}. jq-ref's build runs the forward recurrence of {@code jn} for the order
 * {@code Integer.MIN_VALUE}, whose negation is itself, as 2^31 - 1 steps, the order taken as unsigned; this does the
 * same, so that the order of a number outside {@code int} gives jq-ref's result.
 */
final class Bessel {
  private static final double HUGE = 1e300;
  private static final double INV_SQRT_PI = 5.64189583547756279280e-01;
  private static final double TPI = 6.36619772367581382433e-01;

  // j0 on [0, 2]: 1 - x^2/4 + x^4 R0/S0.
  private static final double R02 = 1.56249999999999947958e-02;
  private static final double R03 = -1.89979294238854721751e-04;
  private static final double R04 = 1.82954049532700665670e-06;
  private static final double R05 = -4.61832688532103189199e-09;
  private static final double S01 = 1.56191029464890010492e-02;
  private static final double S02 = 1.16926784663337450260e-04;
  private static final double S03 = 5.13546550207318111446e-07;
  private static final double S04 = 1.16614003333790000205e-09;

  // y0 on (0, 2): U/V + (2/pi) j0(x) log(x).
  private static final double U00 = -7.38042951086872317523e-02;
  private static final double U01 = 1.76666452509181115538e-01;
  private static final double U02 = -1.38185671945596898896e-02;
  private static final double U03 = 3.47453432093683650238e-04;
  private static final double U04 = -3.81407053724364161125e-06;
  private static final double U05 = 1.95590137035022920206e-08;
  private static final double U06 = -3.98205194132103398453e-11;
  private static final double V01 = 1.27304834834123699328e-02;
  private static final double V02 = 7.60068627350353253702e-05;
  private static final double V03 = 2.59150851840457805467e-07;
  private static final double V04 = 4.41110311332675467403e-10;

  // j1 on [0, 2]: x/2 + x^3 R/S.
  private static final double R00 = -6.25000000000000000000e-02;
  private static final double R01 = 1.40705666955189706048e-03;
  private static final double R02_1 = -1.59955631084035597520e-05;
  private static final double R03_1 = 4.96727999609584448412e-08;
  private static final double S01_1 = 1.91537599538363460805e-02;
  private static final double S02_1 = 1.85946785588630915560e-04;
  private static final double S03_1 = 1.17718464042623683263e-06;
  private static final double S04_1 = 5.04636257076217042715e-09;
  private static final double S05_1 = 1.23542274426137913908e-11;

  // The rational parts of P and Q, for x in [8, inf), [4.5454, 8), [2.8571, 4.5454) and [2, 2.8571).
  private static final double[] P0_R8 = {
    0.00000000000000000000e+00, -7.03124999999900357484e-02, -8.08167041275349795626e+00, -2.57063105679704847262e+02,
    -2.48521641009428822144e+03, -5.25304380490729545272e+03,
  };
  private static final double[] P0_S8 = {
    1.16534364619668181717e+02, 3.83374475364121826715e+03, 4.05978572648472545552e+04, 1.16752972564375915681e+05,
    4.76277284146730962675e+04,
  };
  private static final double[] P0_R5 = {
    -1.14125464691894502584e-11, -7.03124940873599280078e-02, -4.15961064470587782438e+00, -6.76747652265167261021e+01,
    -3.31231299649172967747e+02, -3.46433388365604912451e+02,
  };
  private static final double[] P0_S5 = {
    6.07539382692300335975e+01, 1.05125230595704579173e+03, 5.97897094333855784498e+03, 9.62544514357774460223e+03,
    2.40605815922939109441e+03,
  };
  private static final double[] P0_R3 = {
    -2.54704601771951915620e-09, -7.03119616381481654654e-02, -2.40903221549529611423e+00, -2.19659774734883086467e+01,
    -5.80791704701737572236e+01, -3.14479470594888503854e+01,
  };
  private static final double[] P0_S3 = {
    3.58560338055209726349e+01, 3.61513983050303863820e+02, 1.19360783792111533330e+03, 1.12799679856907414432e+03,
    1.73580930813335754692e+02,
  };
  private static final double[] P0_R2 = {
    -8.87534333032526411254e-08, -7.03030995483624743247e-02, -1.45073846780952986357e+00, -7.63569613823527770791e+00,
    -1.11931668860356747786e+01, -3.23364579351335335033e+00,
  };
  private static final double[] P0_S2 = {
    2.22202997532088808441e+01, 1.36206794218215208048e+02, 2.70470278658083486789e+02, 1.53875394208320329881e+02,
    1.46576176948256193810e+01,
  };
  private static final double[] Q0_R8 = {
    0.00000000000000000000e+00, 7.32421874999935051953e-02, 1.17682064682252693899e+01, 5.57673380256401856059e+02,
    8.85919720756468632317e+03, 3.70146267776887834771e+04,
  };
  private static final double[] Q0_S8 = {
    1.63776026895689824414e+02, 8.09834494656449805916e+03, 1.42538291419120476348e+05, 8.03309257119514397345e+05,
    8.40501579819060512818e+05, -3.43899293537866615225e+05,
  };
  private static final double[] Q0_R5 = {
    1.84085963594515531381e-11, 7.32421766612684765896e-02, 5.83563508962056953777e+00, 1.35111577286449829671e+02,
    1.02724376596164097464e+03, 1.98997785864605384631e+03,
  };
  private static final double[] Q0_S5 = {
    8.27766102236537761883e+01, 2.07781416421392987104e+03, 1.88472887785718085070e+04, 5.67511122894947329769e+04,
    3.59767538425114471465e+04, -5.35434275601944773371e+03,
  };
  private static final double[] Q0_R3 = {
    4.37741014089738620906e-09, 7.32411180042911447163e-02, 3.34423137516170720929e+00, 4.26218440745412650017e+01,
    1.70808091340565596283e+02, 1.66733948696651168575e+02,
  };
  private static final double[] Q0_S3 = {
    4.87588729724587182091e+01, 7.09689221056606015736e+02, 3.70414822620111362994e+03, 6.46042516752568917582e+03,
    2.51633368920368957333e+03, -1.49247451836156386662e+02,
  };
  private static final double[] Q0_R2 = {
    1.50444444886983272379e-07, 7.32234265963079278272e-02, 1.99819174093815998816e+00, 1.44956029347885735348e+01,
    3.16662317504781540833e+01, 1.62527075710929267416e+01,
  };
  private static final double[] Q0_S2 = {
    3.03655848355219184498e+01, 2.69348118608049844624e+02, 8.44783757595320139444e+02, 8.82935845112488550512e+02,
    2.12666388511798828631e+02, -5.31095493882666946917e+00,
  };
  private static final double[] Y1_U = {
    -1.96057090646238940668e-01, 5.04438716639811282616e-02, -1.91256895875763547298e-03, 2.35252600561610495928e-05,
    -9.19099158039878874504e-08,
  };
  private static final double[] Y1_V = {
    1.99167318236649903973e-02, 2.02552581025135171496e-04, 1.35608801097516229404e-06, 6.22741452364621501295e-09,
    1.66559246207992079114e-11,
  };
  private static final double[] P1_R8 = {
    0.00000000000000000000e+00, 1.17187499999988647970e-01, 1.32394806593073575129e+01, 4.12051854307378562225e+02,
    3.87474538913960532227e+03, 7.91447954031891731574e+03,
  };
  private static final double[] P1_S8 = {
    1.14207370375678408436e+02, 3.65093083420853463394e+03, 3.69562060269033463555e+04, 9.76027935934950801311e+04,
    3.08042720627888811578e+04,
  };
  private static final double[] P1_R5 = {
    1.31990519556243522749e-11, 1.17187493190614097638e-01, 6.80275127868432871736e+00, 1.08308182990189109773e+02,
    5.17636139533199752805e+02, 5.28715201363337541807e+02,
  };
  private static final double[] P1_S5 = {
    5.92805987221131331921e+01, 9.91401418733614377743e+02, 5.35326695291487976647e+03, 7.84469031749551231769e+03,
    1.50404688810361062679e+03,
  };
  private static final double[] P1_R3 = {
    3.02503916137373618024e-09, 1.17186865567253592491e-01, 3.93297750033315640650e+00, 3.51194035591636932736e+01,
    9.10550110750781271918e+01, 4.85590685197364919645e+01,
  };
  private static final double[] P1_S3 = {
    3.47913095001251519989e+01, 3.36762458747825746741e+02, 1.04687139975775130551e+03, 8.90811346398256432622e+02,
    1.03787932439639277504e+02,
  };
  private static final double[] P1_R2 = {
    1.07710830106873743082e-07, 1.17176219462683348094e-01, 2.36851496667608785174e+00, 1.22426109148261232917e+01,
    1.76939711271687727390e+01, 5.07352312588818499250e+00,
  };
  private static final double[] P1_S2 = {
    2.14364859363821409488e+01, 1.25290227168402751090e+02, 2.32276469057162813669e+02, 1.17679373287147100768e+02,
    8.36463893371618283368e+00,
  };
  private static final double[] Q1_R8 = {
    0.00000000000000000000e+00, -1.02539062499992714161e-01, -1.62717534544589987888e+01, -7.59601722513950107896e+02,
    -1.18498066702429587167e+04, -4.84385124285750353010e+04,
  };
  private static final double[] Q1_S8 = {
    1.61395369700722909556e+02, 7.82538599923348465381e+03, 1.33875336287249578163e+05, 7.19657723683240939863e+05,
    6.66601232617776375264e+05, -2.94490264303834643215e+05,
  };
  private static final double[] Q1_R5 = {
    -2.08979931141764104297e-11, -1.02539050241375426231e-01, -8.05644828123936029840e+00, -1.83669607474888380239e+02,
    -1.37319376065508163265e+03, -2.61244440453215656817e+03,
  };
  private static final double[] Q1_S5 = {
    8.12765501384335777857e+01, 1.99179873460485964642e+03, 1.74684851924908907677e+04, 4.98514270910352279316e+04,
    2.79480751638918118260e+04, -4.71918354795128470869e+03,
  };
  private static final double[] Q1_R3 = {
    -5.07831226461766561369e-09, -1.02537829820837089745e-01, -4.61011581139473403113e+00, -5.78472216562783643212e+01,
    -2.28244540737631695038e+02, -2.19210128478909325622e+02,
  };
  private static final double[] Q1_S3 = {
    4.76651550323729509273e+01, 6.73865112676699709482e+02, 3.38015286679526343505e+03, 5.54772909720722782367e+03,
    1.90311919338810798763e+03, -1.35201191444307340817e+02,
  };
  private static final double[] Q1_R2 = {
    -1.78381727510958865572e-07, -1.02517042607985553460e-01, -2.75220568278187460720e+00, -1.96636162643703720221e+01,
    -4.23253133372830490089e+01, -2.13719211703704061733e+01,
  };
  private static final double[] Q1_S2 = {
    2.95333629060523854548e+01, 2.52981549982190529136e+02, 7.57502834868645436472e+02, 7.39393205320467245656e+02,
    1.55949003336666123687e+02, -4.95949898822628210127e+00,
  };

  /** The loop steps between two ticks of {@link #jn} and {@link #yn}. */
  private static final int STEPS_PER_TICK = 1024;

  private Bessel() {}

  /** The Bessel function of the first kind of order 0. */
  static double j0(double x) {
    int ix = high(x) & 0x7fffffff;
    if (ix >= 0x7ff00000) {
      return 1 / (x * x);
    }
    x = Math.abs(x);
    if (ix >= 0x40000000) { // |x| >= 2
      double s = StrictMath.sin(x);
      double c = StrictMath.cos(x);
      double ss = s - c;
      double cc = s + c;
      if (ix < 0x7fe00000) { // x + x does not overflow
        double z = -StrictMath.cos(x + x);
        if (s * c < 0) {
          cc = z / ss;
        } else {
          ss = z / cc;
        }
      }
      if (ix > 0x48000000) {
        return (INV_SQRT_PI * cc) / StrictMath.sqrt(x);
      }
      double u = pzero(x);
      double v = qzero(x);
      return INV_SQRT_PI * (u * cc - v * ss) / StrictMath.sqrt(x);
    }
    if (ix < 0x3f200000) { // |x| < 2^-13
      if (ix < 0x3e400000) { // |x| < 2^-27
        return 1;
      }
      return 1 - x * x / 4;
    }
    double z = x * x;
    double r = z * (R02 + z * (R03 + z * (R04 + z * R05)));
    double s = 1 + z * (S01 + z * (S02 + z * (S03 + z * S04)));
    if (ix < 0x3FF00000) { // |x| < 1
      return 1 + z * ((r / s) - 0.25);
    }
    double u = x / 2;
    return (1 + u) * (1 - u) + z * (r / s);
  }

  /** The Bessel function of the second kind of order 0: NaN below 0, -inf at 0. */
  static double y0(double x) {
    int hx = high(x);
    int lx = low(x);
    int ix = hx & 0x7fffffff;
    if (ix >= 0x7ff00000) {
      return 1 / (x + x * x);
    }
    if ((ix | lx) == 0) {
      return Double.NEGATIVE_INFINITY;
    }
    if (hx < 0) {
      return Libm.INVALID;
    }
    if (ix >= 0x40000000) { // x >= 2
      double s = StrictMath.sin(x);
      double c = StrictMath.cos(x);
      double ss = s - c;
      double cc = s + c;
      if (ix < 0x7fe00000) { // x + x does not overflow
        double z = -StrictMath.cos(x + x);
        if (s * c < 0) {
          cc = z / ss;
        } else {
          ss = z / cc;
        }
      }
      if (ix > 0x48000000) {
        return (INV_SQRT_PI * ss) / StrictMath.sqrt(x);
      }
      double u = pzero(x);
      double v = qzero(x);
      return INV_SQRT_PI * (u * ss + v * cc) / StrictMath.sqrt(x);
    }
    if (ix <= 0x3e400000) { // x < 2^-27
      return U00 + TPI * StrictMath.log(x);
    }
    double z = x * x;
    double u = U00 + z * (U01 + z * (U02 + z * (U03 + z * (U04 + z * (U05 + z * U06)))));
    double v = 1 + z * (V01 + z * (V02 + z * (V03 + z * V04)));
    return u / v + TPI * (j0(x) * StrictMath.log(x));
  }

  /** The Bessel function of the first kind of order 1. */
  static double j1(double x) {
    int hx = high(x);
    int ix = hx & 0x7fffffff;
    if (ix >= 0x7ff00000) {
      return 1 / x;
    }
    double y = Math.abs(x);
    if (ix >= 0x40000000) { // |x| >= 2
      double s = StrictMath.sin(y);
      double c = StrictMath.cos(y);
      double ss = -s - c;
      double cc = s - c;
      if (ix < 0x7fe00000) { // y + y does not overflow
        double z = StrictMath.cos(y + y);
        if (s * c > 0) {
          cc = z / ss;
        } else {
          ss = z / cc;
        }
      }
      double z;
      if (ix > 0x48000000) {
        z = (INV_SQRT_PI * cc) / StrictMath.sqrt(y);
      } else {
        double u = pone(y);
        double v = qone(y);
        z = INV_SQRT_PI * (u * cc - v * ss) / StrictMath.sqrt(y);
      }
      return hx < 0 ? -z : z;
    }
    if (ix < 0x3e400000) { // |x| < 2^-27
      return 0.5 * x;
    }
    double z = x * x;
    double r = z * (R00 + z * (R01 + z * (R02_1 + z * R03_1)));
    double s = 1 + z * (S01_1 + z * (S02_1 + z * (S03_1 + z * (S04_1 + z * S05_1))));
    r *= x;
    return x * 0.5 + r / s;
  }

  /** The Bessel function of the second kind of order 1: NaN below 0, -inf at 0. */
  static double y1(double x) {
    int hx = high(x);
    int lx = low(x);
    int ix = hx & 0x7fffffff;
    if (ix >= 0x7ff00000) {
      return 1 / (x + x * x);
    }
    if ((ix | lx) == 0) {
      return Double.NEGATIVE_INFINITY;
    }
    if (hx < 0) {
      return Libm.INVALID;
    }
    if (ix >= 0x40000000) { // x >= 2
      double s = StrictMath.sin(x);
      double c = StrictMath.cos(x);
      double ss = -s - c;
      double cc = s - c;
      if (ix < 0x7fe00000) { // x + x does not overflow
        double z = StrictMath.cos(x + x);
        if (s * c > 0) {
          cc = z / ss;
        } else {
          ss = z / cc;
        }
      }
      if (ix > 0x48000000) {
        return (INV_SQRT_PI * ss) / StrictMath.sqrt(x);
      }
      double u = pone(x);
      double v = qone(x);
      return INV_SQRT_PI * (u * ss + v * cc) / StrictMath.sqrt(x);
    }
    if (ix <= 0x3c900000) { // x < 2^-54
      return -TPI / x;
    }
    double z = x * x;
    double u = Y1_U[0] + z * (Y1_U[1] + z * (Y1_U[2] + z * (Y1_U[3] + z * Y1_U[4])));
    double v = 1 + z * (Y1_V[0] + z * (Y1_V[1] + z * (Y1_V[2] + z * (Y1_V[3] + z * Y1_V[4]))));
    return x * (u / v) + TPI * (j1(x) * StrictMath.log(x) - 1 / x);
  }

  /**
   * The Bessel function of the first kind of order {@code n}: J(-n, x) = J(n, -x), and J(n, -x) = (-1)^n J(n, x). Its
   * recurrences tick on {@code state}.
   */
  static double jn(RunState state, int n, double x) {
    int hx = high(x);
    int lx = low(x);
    int ix = hx & 0x7fffffff;
    if ((ix | ((lx | -lx) >>> 31)) > 0x7ff00000) { // NaN
      return x + x;
    }
    if (n < 0) {
      n = -n;
      x = -x;
      hx ^= 0x80000000;
    }
    if (n == 0) {
      return j0(x);
    }
    if (n == 1) {
      return j1(x);
    }
    int sgn = (n & 1) & (hx >> 31); // even n: 0, odd n: the sign of x
    x = Math.abs(x);
    double b;
    if ((ix | lx) == 0 || ix >= 0x7ff00000) { // x is 0 or inf
      b = 0;
    } else if ((double) n <= x) {
      // The forward recurrence J(n+1, x) = 2n/x J(n, x) - J(n-1, x) is stable.
      if (ix >= 0x52D00000) { // x > 2^302: J(n, x) = cos(x - (2n+1) pi/4) sqrt(2/(pi x))
        double s = StrictMath.sin(x);
        double c = StrictMath.cos(x);
        double temp =
            switch (n & 3) {
              case 0 -> c + s;
              case 1 -> -c + s;
              case 2 -> -c - s;
              default -> c - s;
            };
        b = INV_SQRT_PI * temp / StrictMath.sqrt(x);
      } else {
        double a = j0(x);
        b = j1(x);
        // The order as unsigned, as jq-ref's build runs it: 2^31 for Integer.MIN_VALUE.
        for (int i = 1; Integer.compareUnsigned(i, n) < 0; i++) {
          tick(state, i);
          double temp = b;
          b = b * ((double) (i + i) / x) - a; // avoids underflow
          a = temp;
        }
      }
    } else if (ix < 0x3e100000) { // x < 2^-29: J(n, x) = (x/2)^n / n!, the first term of its Taylor series
      if (n > 33) { // underflows
        b = 0;
      } else {
        double temp = x * 0.5;
        b = temp;
        double a = 1;
        for (int i = 2; i <= n; i++) {
          a *= i; // n!
          b *= temp; // (x/2)^n
        }
        b = b / a;
      }
    } else {
      b = backward(state, n, x);
    }
    return sgn == 1 ? -b : b;
  }

  /**
   * jn's backward recurrence for an order {@code n} above {@code x}: J(n, x) / J(n-1, x) from the continued fraction
   * 1 / (w - 1 / (w + h - 1 / (w + 2h - ...))), w = 2n/x, h = 2/x, to as many terms k as make Q(k) pass 1e9, then
   * down to the orders 0 and 1, scaled against overflow, and normalised by j0 or j1, whichever is larger.
   */
  private static double backward(RunState state, int n, double x) {
    double w = (n + n) / x;
    double h = 2.0 / x;
    double q0 = w;
    double z = w + h;
    double q1 = w * z - 1.0;
    int k = 1;
    while (q1 < 1.0e9) {
      tick(state, k);
      k += 1;
      z += h;
      double tmp = z * q1 - q0;
      q0 = q1;
      q1 = tmp;
    }
    int m = n + n;
    double t = 0;
    for (int i = 2 * (n + k), steps = 1; i >= m; i -= 2, steps++) {
      tick(state, steps);
      t = 1 / (i / x - t);
    }
    double a = t;
    double b = 1;
    // log((2/x)^n n!) is about n log(2n/x): past the log of the largest double, the recurrence may overflow and its
    // result is likely to underflow to 0.
    double tmp = n;
    double v = 2 / x;
    tmp = tmp * StrictMath.log(Math.abs(v * tmp));
    double di = (double) ((n - 1) + (n - 1));
    if (tmp < 7.09782712893383973096e+02) {
      for (int i = n - 1; i > 0; i--) {
        tick(state, i);
        double temp = b;
        b *= di;
        b = b / x - a;
        a = temp;
        di -= 2;
      }
    } else {
      for (int i = n - 1; i > 0; i--) {
        tick(state, i);
        double temp = b;
        b *= di;
        b = b / x - a;
        a = temp;
        di -= 2;
        if (b > 1e100) { // scales b to avoid a spurious overflow
          a /= b;
          t /= b;
          b = 1;
        }
      }
    }
    z = j0(x);
    w = j1(x);
    return Math.abs(z) >= Math.abs(w) ? t * z / b : t * w / a;
  }

  /**
   * The Bessel function of the second kind of order {@code n}: NaN below 0, and Y(-n, x) = (-1)^n Y(n, x), at 0 too:
   * -inf, +inf for an odd negative order. Its recurrence stops at -inf and ticks on {@code state}.
   */
  static double yn(RunState state, int n, double x) {
    int hx = high(x);
    int lx = low(x);
    int ix = hx & 0x7fffffff;
    if ((ix | ((lx | -lx) >>> 31)) > 0x7ff00000) { // NaN
      return x + x;
    }
    int sign = 1;
    if (n < 0) {
      n = -n;
      sign = 1 - ((n & 1) << 1);
    }
    if ((ix | lx) == 0) { // the sign of an odd negative order applies to the pole, as in jq-ref
      return sign > 0 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    }
    if (hx < 0) {
      return Libm.INVALID;
    }
    if (n == 0) {
      return y0(x);
    }
    if (n == 1) {
      return sign * y1(x);
    }
    if (ix == 0x7ff00000) {
      return 0;
    }
    double b;
    if (ix >= 0x52D00000) { // x > 2^302: Y(n, x) = sin(x - (2n+1) pi/4) sqrt(2/(pi x))
      double s = StrictMath.sin(x);
      double c = StrictMath.cos(x);
      double temp =
          switch (n & 3) {
            case 0 -> s - c;
            case 1 -> -s - c;
            case 2 -> -s + c;
            default -> s + c;
          };
      b = INV_SQRT_PI * temp / StrictMath.sqrt(x);
    } else {
      double a = y0(x);
      b = y1(x);
      for (int i = 1; i < n && b != Double.NEGATIVE_INFINITY; i++) {
        tick(state, i);
        double temp = b;
        b = ((double) (i + i) / x) * b - a;
        a = temp;
      }
    }
    return sign > 0 ? b : -b;
  }

  /**
   * One tick on {@code state} when {@code step} is a multiple of {@link #STEPS_PER_TICK}: a loop that passes each of its
   * steps' numbers once, counting up or down, ticks once per that many steps.
   */
  private static void tick(RunState state, int step) {
    if (step % STEPS_PER_TICK == 0) {
      state.tick();
    }
  }

  /** P(0, x) for x >= 2: 1 + R/S, R and S polynomials in 1/x^2. */
  private static double pzero(double x) {
    int ix = high(x) & 0x7fffffff;
    double[] p;
    double[] q;
    if (ix >= 0x40200000) {
      p = P0_R8;
      q = P0_S8;
    } else if (ix >= 0x40122E8B) {
      p = P0_R5;
      q = P0_S5;
    } else if (ix >= 0x4006DB6D) {
      p = P0_R3;
      q = P0_S3;
    } else {
      p = P0_R2;
      q = P0_S2;
    }
    double z = 1 / (x * x);
    double r = p[0] + z * (p[1] + z * (p[2] + z * (p[3] + z * (p[4] + z * p[5]))));
    double s = 1 + z * (q[0] + z * (q[1] + z * (q[2] + z * (q[3] + z * q[4]))));
    return 1 + r / s;
  }

  /** Q(0, x) for x >= 2: (-1/8 + R/S) / x, R and S polynomials in 1/x^2. */
  private static double qzero(double x) {
    int ix = high(x) & 0x7fffffff;
    double[] p;
    double[] q;
    if (ix >= 0x40200000) {
      p = Q0_R8;
      q = Q0_S8;
    } else if (ix >= 0x40122E8B) {
      p = Q0_R5;
      q = Q0_S5;
    } else if (ix >= 0x4006DB6D) {
      p = Q0_R3;
      q = Q0_S3;
    } else {
      p = Q0_R2;
      q = Q0_S2;
    }
    double z = 1 / (x * x);
    double r = p[0] + z * (p[1] + z * (p[2] + z * (p[3] + z * (p[4] + z * p[5]))));
    double s = 1 + z * (q[0] + z * (q[1] + z * (q[2] + z * (q[3] + z * (q[4] + z * q[5])))));
    return (r / s - 0.125) / x;
  }

  /** P(1, x) for x >= 2: 1 + R/S, R and S polynomials in 1/x^2. */
  private static double pone(double x) {
    int ix = high(x) & 0x7fffffff;
    double[] p;
    double[] q;
    if (ix >= 0x40200000) {
      p = P1_R8;
      q = P1_S8;
    } else if (ix >= 0x40122E8B) {
      p = P1_R5;
      q = P1_S5;
    } else if (ix >= 0x4006DB6D) {
      p = P1_R3;
      q = P1_S3;
    } else {
      p = P1_R2;
      q = P1_S2;
    }
    double z = 1 / (x * x);
    double r = p[0] + z * (p[1] + z * (p[2] + z * (p[3] + z * (p[4] + z * p[5]))));
    double s = 1 + z * (q[0] + z * (q[1] + z * (q[2] + z * (q[3] + z * q[4]))));
    return 1 + r / s;
  }

  /** Q(1, x) for x >= 2: (3/8 + R/S) / x, R and S polynomials in 1/x^2. */
  private static double qone(double x) {
    int ix = high(x) & 0x7fffffff;
    double[] p;
    double[] q;
    if (ix >= 0x40200000) {
      p = Q1_R8;
      q = Q1_S8;
    } else if (ix >= 0x40122E8B) {
      p = Q1_R5;
      q = Q1_S5;
    } else if (ix >= 0x4006DB6D) {
      p = Q1_R3;
      q = Q1_S3;
    } else {
      p = Q1_R2;
      q = Q1_S2;
    }
    double z = 1 / (x * x);
    double r = p[0] + z * (p[1] + z * (p[2] + z * (p[3] + z * (p[4] + z * p[5]))));
    double s = 1 + z * (q[0] + z * (q[1] + z * (q[2] + z * (q[3] + z * (q[4] + z * q[5])))));
    return (0.375 + r / s) / x;
  }

  /** The high 32 bits of {@code x}: its sign, exponent and the top of its fraction. */
  static int high(double x) {
    return (int) (Double.doubleToRawLongBits(x) >>> 32);
  }

  /** The low 32 bits of {@code x}'s fraction. */
  static int low(double x) {
    return (int) Double.doubleToRawLongBits(x);
  }
}
