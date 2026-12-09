/*
 * Translated from FreeBSD's msun (https://github.com/freebsd/freebsd-src), revision
 * 9a6e1be71bf3a628b1cec4afbf7cd1b66b4c86c8: tgamma, large_gam, ratfun_gam, small_gam, smaller_gam and neg_gam in
 * lib/msun/bsdsrc/b_tgamma.c, __log__D in lib/msun/bsdsrc/b_log.c, __exp__D in lib/msun/bsdsrc/b_exp.c, the branches
 * of sinpi below 1/4 in lib/msun/src/s_sinpi.c and of cospi below 1/2 in lib/msun/src/s_cospi.c, __kernel_sinpi in
 * lib/msun/src/k_sinpi.h and __kernel_cospi in lib/msun/src/k_cospi.h, with the coefficients they use. Their
 * notices:
 *
 * b_tgamma.c and b_log.c:
 *
 * Copyright (c) 1992, 1993
 *	The Regents of the University of California.  All rights reserved.
 *
 * b_exp.c:
 *
 * Copyright (c) 1985, 1993
 *	The Regents of the University of California.  All rights reserved.
 *
 * all three:
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 * 1. Redistributions of source code must retain the above copyright
 *    notice, this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright
 *    notice, this list of conditions and the following disclaimer in the
 *    documentation and/or other materials provided with the distribution.
 * 3. Neither the name of the University nor the names of its contributors
 *    may be used to endorse or promote products derived from this software
 *    without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE REGENTS AND CONTRIBUTORS ``AS IS'' AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED.  IN NO EVENT SHALL THE REGENTS OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS
 * OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION)
 * HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
 * LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY
 * OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF
 * SUCH DAMAGE.
 *
 * b_tgamma.c's attribution:
 *
 *    This code by P. McIlroy, Oct 1992;
 *
 *    The financial support of UUNET Communications Services is greatfully
 *    acknowledged.
 *
 * s_sinpi.c and s_cospi.c:
 *
 * Copyright (c) 2017, 2023 Steven G. Kargl
 * All rights reserved.
 *
 * k_sinpi.h and k_cospi.h:
 *
 * Copyright (c) 2017 Steven G. Kargl
 * All rights reserved.
 *
 * all four:
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 * 1. Redistributions of source code must retain the above copyright
 *    notice unmodified, this list of conditions, and the following
 *    disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright
 *    notice, this list of conditions and the following disclaimer in the
 *    documentation and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE AUTHOR ``AS IS'' AND ANY EXPRESS OR
 * IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 * OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY DIRECT, INDIRECT,
 * INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
 * NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 * THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF
 * THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 *
 * The notices ship in the jq-core jar as META-INF/LICENSE-freebsd-msun.
 */
package dev.rail8.jq.internal.op;

/**
 * {@code tgamma}, the gamma function, as FreeBSD's msun computes it. From 6 up, exp of Stirling's series, kept in extra
 * precision as a pair of doubles; below 6, the recurrence G(x + 1) = x G(x) down or up to a rational approximation
 * around the minimum at 1.4616; near 0, 1/x; below 0, the reflection G(x) = pi / (sin(pi x) x G(-x)), with exp and log
 * in extra precision below -170. A negative integer and -inf give NaN, a pole at 0 the infinity of its sign.
 */
final class Tgamma {
  /** A double in extra precision: {@code a + b}, {@code a} often rounded to single precision. */
  private record Pair(double a, double b) {}

  private static final double TINY = 1e-300;
  private static final double PI = 3.14159265358979323846;

  // Stirling's series for x >= 6.
  private static final double LN2PI_HI = 0.41894531250000000;
  private static final double LN2PI_LO = -6.7792953272582197e-6;
  private static final double PA0 = 8.3333333333333329e-02;
  private static final double PA1 = -2.7777777777735404e-03;
  private static final double PA2 = 7.9365079044114095e-04;
  private static final double PA3 = -5.9523715464225254e-04;
  private static final double PA4 = 8.4161391899445698e-04;
  private static final double PA5 = -1.9065246069191080e-03;
  private static final double PA6 = 5.9047708485785158e-03;
  private static final double PA7 = -1.6484018705183290e-02;

  // The rational approximation a0 + z^2 P(z) / Q(z) on [1.066, 2.066].
  private static final double A0_HI = 8.8560319441088875e-01;
  private static final double A0_LO = -4.9642368725563397e-17;
  private static final double P0 = 6.2138957182182086e-1;
  private static final double P1 = 2.6575719865153347e-1;
  private static final double P2 = 5.5385944642991746e-3;
  private static final double P3 = 1.3845669830409657e-3;
  private static final double P4 = 2.4065995003271137e-3;
  private static final double Q0 = 1.4501953125000000e+0;
  private static final double Q1 = 1.0625852194801617e+0;
  private static final double Q2 = -2.0747456194385994e-1;
  private static final double Q3 = -1.4673413178200542e-1;
  private static final double Q4 = 3.0787817615617552e-2;
  private static final double Q5 = 5.1244934798066622e-3;
  private static final double Q6 = -1.7601274143166700e-3;
  private static final double Q7 = 9.3502102357378894e-5;
  private static final double Q8 = 6.1327550747244396e-6;

  /** The left end of the rational approximation, less 1. */
  private static final double LEFT = -0.3955078125;

  /** The minimum of gamma, less 1. */
  private static final double X0 = 4.6163214496836236e-1;

  /** Where gamma overflows. */
  private static final double XMAX = 171.624376956302725;

  /** Below it in magnitude, gamma is 1/x. */
  private static final double IOTA = 0x1p-56;

  // __log__D: log(1 + f/F) on [0, 1/256], and log(F) for F = 1 + j/128 as a head and a tail.
  private static final int N = 128;
  private static final double LA1 = 8.3333333333333329e-02;
  private static final double LA2 = 1.2499999999943598e-02;
  private static final double LA3 = 2.2321527525957776e-03;
  private static final double[] LOG_F_HEAD = {
    0., .007782140442060381246, .015504186535963526694, .023167059281547608406,
    .030771658666765233647, .038318864302141264488, .045809536031242714670, .053244514518837604555,
    .060624621816486978786, .067950661908525944454, .075223421237524235039, .082443669210988446138,
    .089612158689760690322, .096729626458454731618, .103796793681567578460, .110814366340264314203,
    .117783035656430001836, .124703478501032805070, .131576357788617315236, .138402322859292326029,
    .145182009844575077295, .151916042025732167530, .158605030176659056451, .165249572895390883786,
    .171850256926518341060, .178407657472689606947, .184922338493834104156, .191394852999565046047,
    .197825743329758552135, .204215541428766300668, .210564769107350002741, .216873938300523150246,
    .223143551314024080056, .229374101064877322642, .235566071312860003672, .241719936886966024758,
    .247836163904594286577, .253915209980732470285, .259957524436686071567, .265963548496984003577,
    .271933715484010463114, .277868451003087102435, .283768173130738432519, .289633292582948342896,
    .295464212893421063199, .301261330578199704177, .307025035294827830512, .312755710004239517729,
    .318453731118097493890, .324119468654316733591, .329753286372579168528, .335355541920762334484,
    .340926586970454081892, .346466767346100823488, .351976423156884266063, .357455888922231679316,
    .362905493689140712376, .368325561158599157352, .373716409793814818840, .379078352934811846353,
    .384411698910298582632, .389716751140440464951, .394993808240542421117, .400243164127459749579,
    .405465108107819105498, .410659924985338875558, .415827895143593195825, .420969294644237379543,
    .426084395310681429691, .431173464818130014464, .436236766774527495726, .441274560805140936281,
    .446287102628048160113, .451274644139630254358, .456237433481874177232, .461175715122408291790,
    .466089729924533457960, .470979715219073113985, .475845904869856894947, .480688529345570714212,
    .485507815781602403149, .490303988045525329653, .495077266798034543171, .499827869556611403822,
    .504556010751912253908, .509261901790523552335, .513945751101346104405, .518607764208354637958,
    .523248143765158602036, .527867089620485785417, .532464798869114019908, .537041465897345915436,
    .541597282432121573947, .546132437597407260909, .550647117952394182793, .555141507540611200965,
    .559615787935399566777, .564070138285387656651, .568504735352689749561, .572919753562018740922,
    .577315365035246941260, .581691739635061821900, .586049045003164792433, .590387446602107957005,
    .594707107746216934174, .599008189645246602594, .603290851438941899687, .607555250224322662688,
    .611801541106615331955, .616029877215623855590, .620240409751204424537, .624433288012369303032,
    .628608659422752680256, .632766669570628437213, .636907462236194987781, .641031179420679109171,
    .645137961373620782978, .649227946625615004450, .653301272011958644725, .657358072709030238911,
    .661398482245203922502, .665422632544505177065, .669430653942981734871, .673422675212350441142,
    .677398823590920073911, .681359224807238206267, .685304003098281100392, .689233281238557538017,
    .693147180560117703862,
  };
  private static final double[] LOG_F_TAIL = {
    0., -.00000000000000543229938420049, .00000000000000172745674997061, -.00000000000001323017818229233,
    -.00000000000001154527628289872, -.00000000000000466529469958300, .00000000000005148849572685810, -.00000000000002532168943117445,
    -.00000000000005213620639136504, -.00000000000001819506003016881, .00000000000006329065958724544, .00000000000008614512936087814,
    -.00000000000007355770219435028, .00000000000009638067658552277, .00000000000007598636597194141, .00000000000002579999128306990,
    -.00000000000004654729747598444, -.00000000000007556920687451336, .00000000000010195735223708472, -.00000000000017319034406422306,
    -.00000000000007718001336828098, .00000000000010980754099855238, -.00000000000002047235780046195, -.00000000000008372091099235912,
    .00000000000014088127937111135, .00000000000012869017157588257, .00000000000017788850778198106, .00000000000006440856150696891,
    .00000000000016132822667240822, -.00000000000007540916511956188, -.00000000000000036507188831790, .00000000000009120937249914984,
    .00000000000018567570959796010, -.00000000000003149265065191483, -.00000000000009309459495196889, .00000000000017914338601329117,
    -.00000000000001302979717330866, .00000000000023097385217586939, .00000000000023999540484211737, .00000000000015393776174455408,
    -.00000000000036870428315837678, .00000000000036920375082080089, -.00000000000009383417223663699, .00000000000009433398189512690,
    .00000000000041481318704258568, -.00000000000003792316480209314, .00000000000008403156304792424, -.00000000000034262934348285429,
    .00000000000043712191957429145, -.00000000000010475750058776541, -.00000000000011118671389559323, .00000000000037549577257259853,
    .00000000000013912841212197565, .00000000000010775743037572640, .00000000000029391859187648000, -.00000000000042790509060060774,
    .00000000000022774076114039555, .00000000000010849569622967912, -.00000000000023073801945705758, .00000000000015761203773969435,
    .00000000000003345710269544082, -.00000000000041525158063436123, .00000000000032655698896907146, -.00000000000044704265010452446,
    .00000000000034527647952039772, -.00000000000007048962392109746, .00000000000011776978751369214, -.00000000000010774341461609578,
    .00000000000021863343293215910, .00000000000024132639491333131, .00000000000039057462209830700, -.00000000000026570679203560751,
    .00000000000037135141919592021, -.00000000000017166921336082431, -.00000000000028658285157914353, -.00000000000023812542263446809,
    .00000000000006576659768580062, -.00000000000028210143846181267, .00000000000010701931762114254, .00000000000018119346366441110,
    .00000000000009840465278232627, -.00000000000033149150282752542, -.00000000000018302857356041668, -.00000000000016207400156744949,
    .00000000000048303314949553201, -.00000000000071560553172382115, .00000000000088821239518571855, -.00000000000030900580513238244,
    -.00000000000061076551972851496, .00000000000035659969663347830, .00000000000035782396591276383, -.00000000000046226087001544578,
    .00000000000062279762917225156, .00000000000072838947272065741, .00000000000026809646615211673, -.00000000000010960825046059278,
    .00000000000002311949383800537, -.00000000000058469058005299247, -.00000000000002103748251144494, -.00000000000023323182945587408,
    -.00000000000042333694288141916, -.00000000000043933937969737844, .00000000000041341647073835565, .00000000000006841763641591466,
    .00000000000047585534004430641, .00000000000083679678674757695, -.00000000000085763734646658640, .00000000000021913281229340092,
    -.00000000000062242842536431148, -.00000000000010983594325438430, .00000000000065310431377633651, -.00000000000047580199021710769,
    -.00000000000037854251265457040, .00000000000040939233218678664, .00000000000087424383914858291, .00000000000025218188456842882,
    -.00000000000003608131360422557, -.00000000000050518555924280902, .00000000000078699403323355317, -.00000000000067020876961949060,
    .00000000000016108575753932458, .00000000000058527188436251509, -.00000000000035246757297904791, -.00000000000018372084495629058,
    .00000000000088606689813494916, .00000000000066486268071468700, .00000000000063831615170646519, .00000000000025144230728376072,
    -.00000000000017239444525614834,
  };

  // __exp__D.
  private static final double EP1 = 1.6666666666666660e-01;
  private static final double EP2 = -2.7777777777564776e-03;
  private static final double EP3 = 6.6137564717940088e-05;
  private static final double EP4 = -1.6534060280704225e-06;
  private static final double EP5 = 4.1437773411069054e-08;
  private static final double LN2HI = 0x1.62e42fee00000p-1;
  private static final double LN2LO = 0x1.a39ef35793c76p-33;
  private static final double LNHUGE = 0x1.6602b15b7ecf2p9;
  private static final double LNTINY = -0x1.77af8ebeae354p9;
  private static final double INVLN2 = 0x1.71547652b82fep0;

  // pi as a head of 33 bits and a tail, for sinpi and cospi.
  private static final double PI_HI = 3.1415926814079285e+00;
  private static final double PI_LO = -2.7818135228334233e-08;

  private Tgamma() {}

  /** {@code tgamma(x)}: gamma(x). */
  static double tgamma(double x) {
    if (x >= 6) {
      if (x > XMAX) {
        return Double.POSITIVE_INFINITY;
      }
      Pair u = largeGam(x);
      return expD(u.a(), u.b());
    }
    if (x >= 1 + LEFT + X0) {
      return smallGam(x);
    }
    if (x > IOTA) {
      return smallerGam(x);
    }
    if (x > -IOTA) {
      return 1 / x;
    }
    if (!Double.isFinite(x)) { // NaN or -inf
      return Double.isNaN(x) ? x : Libm.INVALID;
    }
    return negGam(x);
  }

  /**
   * log(G(x)) for x >= 6: (x - 0.5)(log(x) - 1) + 0.5(log(2 pi) - 1) + P(1/x^2)/x, Stirling's series adjusted for
   * equal ripples, the product kept in extra precision.
   */
  private static Pair largeGam(double x) {
    double z = 1 / (x * x);
    double p = PA0 + z * (PA1 + z * (PA2 + z * (PA3 + z * (PA4 + z * (PA5 + z * (PA6 + z * PA7))))));
    p = p / x;
    Pair u = logD(x);
    double ua = u.a() - 1;
    x -= 0.5; // (x - 0.5) as a high and a low part
    double xhi = (float) x;
    double xlo = x - xhi;
    double thi = xhi * ua; // t = (x - 0.5)(log(x) - 1) in extra precision
    double tlo = xlo * ua + x * u.b();
    tlo += LN2PI_LO; // thi + tlo + ln2pi_hi + ln2pi_lo + p
    tlo += p;
    double a = LN2PI_HI + tlo;
    a += thi;
    double b = thi - a;
    b += LN2PI_HI;
    b += tlo;
    return new Pair(a, b);
  }

  /** {@code a0 + (z + c)^2 P(z) / Q(z)} as a pair, its head rounded to single precision. */
  private static Pair ratfunGam(double z, double c) {
    double q = Q0 + z * (Q1 + z * (Q2 + z * (Q3 + z * (Q4 + z * (Q5 + z * (Q6 + z * (Q7 + z * Q8)))))));
    double p = P0 + z * (P1 + z * (P2 + z * (P3 + z * P4)));
    p = p / q;
    double thi = (float) z; // z as a high and a low part
    double tlo = (z - thi) + c;
    tlo *= (thi + z);
    thi *= thi; // (z + c)^2 as a high and a low part
    q = thi;
    thi = (float) q;
    tlo += (q - thi);
    double ra = (float) p; // p/q as a high and a low part
    double rb = p - ra;
    tlo = tlo * p + thi * rb + A0_LO;
    thi *= ra; // t = (z + c)^2 P/Q
    ra = (float) (thi + A0_HI);
    rb = ((A0_HI - ra) + thi) + tlo;
    return new Pair(ra, rb); // a0 + t
  }

  /** G(x) for x in [1 + LEFT + X0, 6): the rational approximation, times the product G(x + 1) = x G(x) reduces by. */
  private static double smallGam(double x) {
    double y = x - 1;
    if (y <= 1 + (LEFT + X0)) {
      Pair yy = ratfunGam(y - X0, 0);
      return yy.a() + yy.b();
    }
    double ra = (float) y;
    double yya = ra - 1;
    y = y - 1;
    double rb = y - yya;
    double yyb = rb;
    for (double ym1 = y - 1; ym1 > LEFT + X0; y = ym1--, yya--) {
      double t = ra * yya;
      rb = ra * yyb + y * rb;
      ra = (float) t;
      rb += (t - ra);
    }
    Pair yy = ratfunGam(y - X0, 0); // r G(y)
    y = rb * (yy.a() + yy.b()) + ra * yy.b();
    y += yy.a() * ra;
    return y;
  }

  /** G(x) for x in (IOTA, 1 + LEFT + X0): G(x + 1) / x, with x + 1 in extra precision. */
  private static double smallerGam(double x) {
    double d;
    double t;
    double xhi;
    double xlo;
    if (x < X0 + LEFT) {
      t = (float) x;
      d = (t + x) * (x - t);
      t *= t;
      xhi = (float) (t + x);
      xlo = x - xhi;
      xlo += t;
      xlo += d;
      t = 1 - X0;
      t += x;
      d = 1 - X0;
      d -= t;
      d += x;
      x = xhi + xlo;
    } else {
      xhi = (float) x;
      xlo = x - xhi;
      t = x - X0;
      d = -X0 - t;
      d += x;
    }
    Pair r = ratfunGam(t, d);
    double ra = r.a();
    d = (float) (ra / x);
    ra -= d * xhi;
    ra -= d * xlo;
    ra += r.b();
    return d + ra / x;
  }

  /** G(x) for x below -IOTA, by reflection: NaN at a negative integer, a signed 0 below -190. */
  private static double negGam(double x) {
    double y = Math.ceil(x);
    if (y == x) { // a negative integer
      return Libm.INVALID;
    }
    double z = y - x;
    if (z > 0.5) {
      z = 1 - z;
    }
    y = y / 2;
    int sgn = y == Math.ceil(y) ? -1 : 1;
    z = z < 0.25 ? sinpi(z) : cospi(0.5 - z);
    if (x < -170) { // G(1 - x) is inf, G(x) may be nonzero
      if (x < -190) {
        return sgn * TINY * TINY;
      }
      y = 1 - x; // exact: 128 < |x| < 255
      Pair lg = largeGam(y);
      Pair lsine = logD(PI / z);
      double lga = lg.a() - lsine.a(); // exact: opposite signs
      double lgb = lg.b() - lsine.b();
      y = -(lga + lgb);
      z = (y + lga) + lgb;
      y = expD(y, z);
      return sgn < 0 ? -y : y;
    }
    y = 1 - x;
    if (1 - y == x) {
      y = tgamma(y);
    } else { // 1 - x is inexact
      y = -x * tgamma(-x);
    }
    if (sgn < 0) {
      y = -y;
    }
    return PI / (y * z);
  }

  /** log(x) for a positive normal x as a pair to 63 bits, its head rounded to single precision. */
  private static Pair logD(double x) {
    // x = 2^m g, 1 <= g < 2; g = F (1 + f/F) with |f| <= 2^-8.
    int m = Math.getExponent(x);
    double g = Math.scalb(x, -m);
    int j = (int) (N * (g - 1) + 0.5);
    double bigF = (1. / N) * j + 1;
    double f = g - bigF;
    g = 1 / (2 * bigF + f);
    double u = 2 * f * g;
    double v = u * u;
    double q = u * v * (LA1 + v * (LA2 + v * LA3));
    double u1;
    if ((m | j) != 0) {
      u1 = u + 513;
      u1 -= 513;
    } else {
      u1 = (float) u;
    }
    double u2 = (2 * (f - bigF * u1) - u1 * f) * g;
    u1 += m * LOG_F_HEAD[N] + LOG_F_HEAD[j];
    u2 += LOG_F_TAIL[j];
    u2 += q;
    u2 += LOG_F_TAIL[N] * m;
    double a = (float) (u1 + u2);
    return new Pair(a, (u1 - a) + u2);
  }

  /** exp(x + c) for |c| < |x| with no overlap: 2^k (1 + r + r c'/(2 - c')) after the reduction by k log(2). */
  private static double expD(double x, double c) {
    if (Double.isNaN(x)) {
      return x;
    }
    if (x > LNHUGE) {
      return Double.POSITIVE_INFINITY;
    }
    if (x < LNTINY) {
      return 0;
    }
    double z = INVLN2 * x;
    int k = (int) (z + Math.copySign(0.5, x));
    double hi = x - k * LN2HI; // exact
    double lo = k * LN2LO - c;
    x = hi - lo;
    z = x * x;
    c = x - z * (EP1 + z * (EP2 + z * (EP3 + z * (EP4 + z * EP5))));
    c = (x * c) / (2 - c);
    return Math.scalb(1 + (hi - (lo - c)), k);
  }

  /** sin(pi x) for x in (0, 1/4). */
  private static double sinpi(double x) {
    int hx = Bessel.high(x);
    if ((hx & 0x7fffffff) < 0x3e200000) { // |x| < 2^-29, scaled against subnormal values
      double hi = Double.longBitsToDouble((long) hx << 32);
      hi *= 0x1p53;
      double lo = x * 0x1p53 - hi;
      double s = (PI_LO + PI_HI) * lo + PI_LO * hi + PI_HI * hi;
      return s * 0x1p-53;
    }
    return kernelSinpi(x);
  }

  /** cos(pi x) for x in [0, 1/4]. */
  private static double cospi(double x) {
    int ix = Bessel.high(x) & 0x7fffffff;
    if (ix < 0x3fd00000) { // |x| < 1/4
      if (ix < 0x3e200000 && (int) x == 0) { // |x| < 2^-29
        return 1;
      }
      return kernelCospi(x);
    }
    return kernelSinpi(0.5 - x);
  }

  /** sin(pi x) for |x| <= 1/4: pi x in extra precision, to fdlibm's sine kernel. */
  private static double kernelSinpi(double x) {
    double hi = (float) x;
    double lo = x - hi;
    lo = lo * (PI_LO + PI_HI) + hi * PI_LO;
    hi *= PI_HI;
    double w = hi + lo;
    lo = (hi - w) + lo;
    return Lgamma.kernelSin(w, lo, true);
  }

  /** cos(pi x) for |x| <= 1/4: pi x in extra precision, to fdlibm's cosine kernel. */
  private static double kernelCospi(double x) {
    double hi = (float) x;
    double lo = x - hi;
    lo = lo * (PI_LO + PI_HI) + hi * PI_LO;
    hi *= PI_HI;
    double w = hi + lo;
    lo = (hi - w) + lo;
    return Lgamma.kernelCos(w, lo);
  }
}
