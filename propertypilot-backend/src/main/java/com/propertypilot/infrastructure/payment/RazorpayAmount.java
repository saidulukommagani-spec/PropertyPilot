package com.propertypilot.infrastructure.payment;

import com.propertypilot.web.exception.BusinessException;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Exact INR rupee-to-paise conversion for Razorpay Orders. */
public final class RazorpayAmount {
    private RazorpayAmount() { }

    public static long toPaise(BigDecimal rupees, String currencyCode) {
        if (currencyCode == null || !"INR".equalsIgnoreCase(currencyCode.trim())) {
            throw new BusinessException("Razorpay pilot checkout supports INR only");
        }
        if (rupees == null || rupees.signum() <= 0) {
            throw new BusinessException("Payment amount must be greater than zero");
        }
        try {
            BigDecimal normalized = rupees.setScale(2, RoundingMode.UNNECESSARY);
            long paise = normalized.movePointRight(2).longValueExact();
            if (paise < 100) {
                throw new BusinessException("Razorpay order amount must be at least INR 1.00");
            }
            return paise;
        } catch (ArithmeticException exception) {
            throw new BusinessException("Payment amount is outside the supported INR precision or range");
        }
    }
}
