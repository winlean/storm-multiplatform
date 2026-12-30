package com.zxhhyj.storm.schema

/**
 * 精确的有符号 Long 定点数（标度 0..18）；SQL NUMERIC(18,6) 范围更窄，
 * 而 SQLite 的 TEXT 比较是按字典序进行的。
 *
 * Exact signed-Long fixed point (scale 0..18); SQL NUMERIC(18,6) is narrower and SQLite TEXT comparisons are lexical.
 */
public class Decimal private constructor(
    /** 不含小数点的数值数字。 Digits of the value without the decimal point. */
    public val unscaled: Long,
    /** 小数位数，取值 0 到 [MAX_SCALE]。 Fractional digit count, 0 to [MAX_SCALE]. */
    public val scale: Int,
) : Comparable<Decimal> {

    public companion object {
        /** 支持的最大标度。 Largest supported scale. */
        public const val MAX_SCALE: Int = 18
        /** 标度为 0 的数值零。 The value zero at scale 0. */
        public val ZERO: Decimal = Decimal(0, 0)

        /**
         * 用未缩放的数字和标度构建一个值。
         *
         * Builds a value from its unscaled digits and scale.
         */
        public fun of(unscaled: Long, scale: Int): Decimal {
            requireScale(scale)
            return Decimal(unscaled, scale)
        }

        /**
         * 解析普通的十进制字面量，保留其标度，并拒绝超出范围的系数。
         *
         * Parses a plain decimal literal, preserving its scale and rejecting out-of-range coefficients.
         */
        public fun parse(text: String): Decimal {
            val trimmed = text.trim()
            val negative = trimmed.startsWith('-')
            val body = if (negative || trimmed.startsWith('+')) trimmed.substring(1) else trimmed
            val dot = body.indexOf('.')
            val scale = if (dot < 0) 0 else body.length - dot - 1
            requireScale(scale)
            val digits = if (dot < 0) body else body.substring(0, dot) + body.substring(dot + 1)
            require(digits.isNotEmpty() && digits.all { it in '0'..'9' }) {
                "Not a decimal literal: $text"
            }
            val signedDigits = if (negative) "-$digits" else digits
            val unscaled = requireNotNull(signedDigits.toLongOrNull()) {
                "Decimal literal out of range: $text"
            }
            return Decimal(unscaled, scale)
        }
    }

    /**
     * 按半数远离零的规则舍入到 [targetScale]；提高标度是精确的，溢出时抛出 [ArithmeticException]。
     *
     * Rounds to [targetScale] half-away-from-zero; increasing scale is exact or throws [ArithmeticException].
     */
    public fun round(targetScale: Int): Decimal {
        requireScale(targetScale)
        if (targetScale >= scale) {
            return Decimal(checkedScale(unscaled, powerOfTen(targetScale - scale)), targetScale)
        }
        val divisor = powerOfTen(scale - targetScale)
        val quotient = unscaled / divisor
        val remainder = kotlin.math.abs(unscaled % divisor)
        val rounded = if (remainder >= divisor / 2) {
            quotient + if (unscaled < 0) -1 else 1
        } else {
            quotient
        }
        return Decimal(rounded, targetScale)
    }

    /**
     * 以两个操作数中较大的标度精确相加；结果超出范围时抛出 [ArithmeticException]。
     *
     * Adds exactly at the larger operand scale or throws [ArithmeticException] if the result does not fit.
     */
    public operator fun plus(other: Decimal): Decimal = combine(other, subtract = false)

    /**
     * 以两个操作数中较大的标度精确相减；结果超出范围时抛出 [ArithmeticException]。
     *
     * Subtracts exactly at the larger operand scale or throws [ArithmeticException] if the result does not fit.
     */
    public operator fun minus(other: Decimal): Decimal = combine(other, subtract = true)

    private fun combine(other: Decimal, subtract: Boolean): Decimal {
        val lowerScale = minOf(scale, other.scale)
        val leftDivisor = powerOfTen(scale - lowerScale)
        val rightDivisor = powerOfTen(other.scale - lowerScale)
        val divisor = maxOf(leftDivisor, rightDivisor)
        val leftWhole = unscaled / leftDivisor
        val rightWhole = other.unscaled / rightDivisor
        var whole = if (subtract) checkedSubtract(leftWhole, rightWhole) else checkedAdd(leftWhole, rightWhole)
        val leftRemainder = unscaled % leftDivisor
        val rightRemainder = other.unscaled % rightDivisor
        var remainder = if (subtract) leftRemainder - rightRemainder else leftRemainder + rightRemainder

        // 让两部分同号，这样只需关心最终结果的取值范围。
        // Make both parts have the same sign so only the final result's range matters.
        if (whole > 0 && remainder < 0) {
            whole--
            remainder += divisor
        } else if (whole < 0 && remainder > 0) {
            whole++
            remainder -= divisor
        }
        return Decimal(checkedAdd(checkedScale(whole, divisor), remainder), maxOf(scale, other.scale))
    }

    override fun compareTo(other: Decimal): Int {
        if (scale == other.scale) return unscaled.compareTo(other.unscaled)
        if (scale > other.scale) return -other.compareTo(this)
        val divisor = powerOfTen(other.scale - scale)
        val wholeComparison = unscaled.compareTo(other.unscaled / divisor)
        return if (wholeComparison != 0) wholeComparison else 0L.compareTo(other.unscaled % divisor)
    }

    override fun equals(other: Any?): Boolean =
        other is Decimal && compareTo(other) == 0

    override fun hashCode(): Int {
        var digits = unscaled
        var normalizedScale = scale
        while (normalizedScale > 0 && digits % 10 == 0L) {
            digits /= 10
            normalizedScale--
        }
        return 31 * digits.hashCode() + normalizedScale
    }

    override fun toString(): String {
        if (scale == 0) return unscaled.toString()
        val digits = unscaled.toString().removePrefix("-").padStart(scale + 1, '0')
        val whole = digits.substring(0, digits.length - scale)
        val fraction = digits.substring(digits.length - scale)
        return (if (unscaled < 0) "-" else "") + whole + "." + fraction
    }
}

private fun requireScale(scale: Int) {
    require(scale in 0..Decimal.MAX_SCALE) { "scale must be in 0..${Decimal.MAX_SCALE}, got $scale" }
}

private fun powerOfTen(exponent: Int): Long {
    var value = 1L
    repeat(exponent) { value *= 10 }
    return value
}

private fun checkedScale(value: Long, factor: Long): Long {
    if (factor == 0L) throw ArithmeticException("Decimal scale factor must not be zero")
    if (value > Long.MAX_VALUE / factor || value < Long.MIN_VALUE / factor) {
        throw ArithmeticException("Decimal overflow")
    }
    return value * factor
}

private fun checkedAdd(left: Long, right: Long): Long {
    if ((right > 0 && left > Long.MAX_VALUE - right) || (right < 0 && left < Long.MIN_VALUE - right)) {
        throw ArithmeticException("Decimal overflow")
    }
    return left + right
}

private fun checkedSubtract(left: Long, right: Long): Long {
    if ((right > 0 && left < Long.MIN_VALUE + right) || (right < 0 && left > Long.MAX_VALUE + right)) {
        throw ArithmeticException("Decimal overflow")
    }
    return left - right
}
