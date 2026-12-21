/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.media;

import java.util.Base64;

/**
 * RFC 6386 fixed trees and probability tables shared by the keyframe and token decoders.
 *
 * <p>Large tables are flattened in RFC dimension order and encoded as Base64 text blocks to keep
 * the algorithm classes readable. Their lengths and contents are verified against the reference
 * tables during development; no runtime resource or external dependency is required.
 *
 * @author kongweiguang
 */
final class Vp8Probabilities {
    static final int B_PRED = 4;
    static final int DCT_EOB = 11;
    static final int COEFF_PROBABILITY_COUNT = 4 * 8 * 3 * 11;
    static final int[] COEFF_BANDS = {
        0, 1, 2, 3, 6, 4, 5, 6, 6, 6, 6, 6, 6, 6, 6, 7
    };
    static final int[] CATEGORY_BASE = {5, 7, 11, 19, 35, 67};
    static final int[][] CATEGORY_PROBS = {
        {159},
        {165, 145},
        {173, 148, 140},
        {176, 155, 140, 135},
        {180, 157, 141, 134, 130},
        {254, 254, 243, 230, 196, 177, 153, 140, 133, 130, 129}
    };
    static final int[] KF_YMODE_TREE = {-B_PRED, 2, 4, 6, 0, -1, -2, -3};
    static final byte[] KF_YMODE_PROBS = {
        (byte) 145, (byte) 156, (byte) 163, (byte) 128
    };
    static final int[] UV_MODE_TREE = {0, 2, -1, 4, -2, -3};
    static final byte[] UV_MODE_PROBS = {(byte) 142, 114, (byte) 183};
    static final int[] BMODE_TREE = {
        0, 2, -1, 4, -2, 6, 8, 12, -3, 10, -5, -6, -4, 14, -7, 16, -8, -9
    };
    static final int[] COEFF_TREE = {
        -DCT_EOB, 2,
        0, 4,
        -1, 6,
        8, 12,
        -2, 10,
        -3, -4,
        14, 16,
        -5, -6,
        18, 20,
        -7, -8,
        -9, -10
    };
    static final int[] YMODE_TO_BMODE = {0, 2, 3, 1};

    /* RFC 6386 section 13.5, flattened as [type][band][context][tree-node]. */
    static final byte[] DEFAULT_COEFF_PROBS = decodeTable(COEFF_PROBABILITY_COUNT, """
        gICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICA/Yj+/+TbgICAgIC9gfL/49X/24CAgGp+4/zW0f//gICAAWL4/+zi//+A
        gIC1he7+3er/moCAgE6GyvfGtP/bgICAAbn5//P/gICAgIC4lvf/7OCAgICAgE1u2P/s5oCAgICAAWX7//H/gICAgICqi/H87NH/
        /4CAgCV0xPPk////gICAAcz+//X/gICAgIDPoPr/7oCAgICAgGZn5//Tq4CAgICAAZj8//D/gICAgICxh/P/6uGAgICAgFCB0//C
        4ICAgICAAQH/gICAgICAgID2Af+AgICAgICAgP+AgICAgICAgICAxiPt38G7oqCRmz6DLcbdrLDcnfzdAUQvktCVp92i/9+AAZXx
        /93g//+AgIC4jer93tz/x4CAgFFjtfKwvvnK//+AAYHo/dbF8sT//4BjedL6ycb/yoCAgBdbo/Kqu/fS//+AAcj2/+r/gICAgIBt
        svH/5/X//4CAgCyCyf3NwP//gICAAYTv+9vR/6WAgIBeiOH72r7//4CAgBZkrvW6of/HgICAAbb5/+jrgICAgIB8j/H/4+qAgICA
        gCNNtfvB0//NgICAAZ33/+zn//+AgIB5jev/4eP//4CAgC1jvPvD2f/ggICAAQH7/9X/gICAgIDLAfj//4CAgICAgIkBsf/g/4CA
        gICA/Qn4+8/Q/8CAgICvDeDzwbn5xv//gEkRq92hs+yn/+qAAV/3/dS3//+AgIDvWvT609H//4CAgJtNw/i8w///gICAARjv+9rb
        /82AgIDJM9v/xLqAgICAgEUuvu/J2v/kgICAAb/7//+AgICAgIDfpfn/1f+AgICAgI18+P//gICAgICAARD4//+AgICAgIC+JOb/
        7P+AgICAgJUB/4CAgICAgICAAeL/gICAgICAgID3wP+AgICAgICAgPCA/4CAgICAgICAAYb8//+AgICAgIDVPvr//4CAgICAgDdd
        /4CAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAyhjV67q/3KDwr/9+Jrboqbjkrv+7gD0uituXsvCq/9iA
        AXDm+se/95///4CmbeT809f/roCAgCdNouistPWy//+AATTc9sbH+dz//4B8Sr/zt8H63f//gBhHgtuaqvO2//+AAbbh+dvw/+CA
        gICVluL82M3/q4CAgBxsqvK3wv7f//+AAVHm/MzL/8CAgIB7ZtH3vMT/6YCAgBRfmfOkrf/LgICAAd74/9jVgICAgICor/b8683/
        /4CAgC901//T1P//gICAAXns/dTW//+AgICNVNX8ycr/24CAgCpQoPCiuf/NgICAAQH/gICAgICAgID0Af+AgICAgICAgO4B/4CA
        gICAgICA
        """);

    /* RFC 6386 section 13.4, with the same flattened layout as DEFAULT_COEFF_PROBS. */
    static final byte[] COEFF_UPDATE_PROBS = decodeTable(COEFF_PROBABILITY_COUNT, """
        ////////////////////////////////////////////sPb////////////f8fz///////////n9/f////////////T8////////
        ///q/v7///////////3///////////////b+///////////v/f7///////////7//v////////////j+///////////7//7/////
        //////////////////////3+///////////7/v7///////////7//v////////////79//7////////6//7//v////////7/////
        ////////////////////////////////////////////////////2f/////////////h/PH9///+/////+r68fr9//3+//////7/
        ///////////f/v7//////////+79/v7///////////j+///////////5/v////////////////////////////3////////////3
        /v////////////////////////////3+///////////8//////////////////////////////7+///////////9////////////
        //////////////////79///////////6//////////////7/////////////////////////////////////////////////////
        ////uvv6///////////q+/T+//////////v78/3+//7///////3+///////////s/f7///////////v9/f7+//////////7+////
        ///////+/v7///////////////////////////7////////////+/v////////////7////////////////////////////+////
        ////////////////////////////////////////////////////////////////////////////////////////////////////
        ////////////////////////////////////////////////////////+P/////////////6/vz+//////////j++f3/////////
        //39///////////2/f3///////////z++/7+//////////78///////////4/v3///////////3//v7///////////v+////////
        ///1+/7///////////39/v////////////v9///////////8/f7////////////+//////////////z////////////5//7/////
        /////////v/////////////9///////////6///////////////////////////////////////////+////////////////////
        ////////
        """);

    /* RFC 6386 section 11.5, flattened as [above][left][tree-node]. */
    static final byte[] KF_BMODE_PROBS = decodeTable(900, """
        53gwWXNxeJhwmLNAfqp2LkZfr0WPUFVSSJtnODoKq9q9EQ2YkEcKJqvVkCIachoRoyzDFQqteRhQwxo+LEBVqi43E4igIc5HPxQI
        cnLQDAniUSgLYLZUHRAkhrdZiWJlaqWUSLtkgp1vIEtQQmanY0o+KOqAKTUJsvGNGghraE8MG9n/VxEHSisakkmmMRedQSZpoDM0
        H3OAV0RHLHIzD7oXLykObra3FRHCQi0ZZsW9FxIWWFiTliouLcTNK2G3dVUmI7M9JzXIVxoVK+irOCIzaHJmHV1NazYgGjMBUSsf
        JxxVqzqlWmJAIhZ0zhciK6ZJRBlqFkCrJOFyIhMVZoS8EEx8PhJOX1U5MjAzwWUjn9dvWS5vPJQfrNvkFRJvcHFNVbP/JnhyKCoB
        xPXRChltZFAIK5oBMxpHWCsdjKbVJSuaPT8em0MtRAHRjk5OEP+AIsWrKSgFZtO3BAHdMzIRqNHAFxlSfWIqWGhVda9SX1Q1WYBk
        cWUtS097LzOAUasBOREFR2Y5NSkxcxUCCmb/phcGJiENeTlJGgFVKQpDik1uWi9yZR0QClWAZcQaORIKZmbVIhQrdRQPJKOARAEa
        ih8kqxumJizlQ1c6qVJzGjuzPztatDumXUmaKCgVdI/RIievOS4WGIABNhElLw8QtyLfMS23LhEhtwZiDyC3QSBJcxyAF4DNKAMJ
        czPAEgbfVyUJcztNQBUvaDcs2gk2NYLiQFpGzSgpFxo5NjlwuAUpJqbVHiIahZh0CiCGSyAMM8D/oCszJxM13RpyIEn/HwlB6gIP
        AXZJWB8jQ2ZVN7pVOBUXbzvNLSXANyZGfElmASJiZj1HJSI1H/PARTxHJkl3HN4lRC2AIgEvC/WrPhETRpJVNz5GSw8JCUD/uHcQ
        JSslmmSjVaABPwlciBxAIMlVVgYcBUD/GfgBOAgRhIn/N3SAOg8UUoc5GnkopDIfiZqFGSPaM2csg4N7HwaeVihAh5TgLbeAFhoR
        g/CaDgHRUwwNNsD/RC8cLRAVW0DeBwHFOBUnmzyKF2bVVRpVVYCAIJKrEgsHP5CrBAT2IxsKkq6rDBqAvlAjY7RQfjYtVX4vV7Az
        KRQgZUuAi3aSdIBVOCkPsOxVJQk+kiQTHqv/YRsURx4Rd3b/ERKKZSY8ijdGKxqOii09PtsBUbxAICkUdZeOFBWjcBMMPcOAMAQY
        """);

    /** Utility class containing only immutable-by-convention RFC tables. */
    private Vp8Probabilities() {
    }

    /** Decodes a fixed RFC probability table; MIME Base64 ignores only text-block line breaks. */
    private static byte[] decodeTable(int expected, String encoded) {
        byte[] table = Base64.getMimeDecoder().decode(encoded);
        if (table.length != expected) {
            throw new ExceptionInInitializerError("Invalid built-in VP8 probability table");
        }
        return table;
    }
}
