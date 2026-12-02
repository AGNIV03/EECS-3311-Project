package libraryagent.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.time.LocalDate;
import libraryagent.domain.copy.BookCopy;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Late fees at the edges of each rule: the due date, the first late day, the end of the student
 * grace period, and the days just before, at and after the $10.00 cap.
 */
class FeeBoundaryTest {

    private static final LocalDate CHECKOUT = LocalDate.of(2026, 10, 1);
    private static final LocalDate DUE = CHECKOUT.plusDays(Loan.LOAN_DAYS);

    private static Loan loanFor(MemberType type) {
        Member member = new Member("M1", "Ana", "a@x.com", type, false, new ReadingPreferences());
        return new Loan("L1", new BookCopy("C1", new Book("978-1", "Dune", "Frank Herbert", 600, "")), member, CHECKOUT);
    }

    private static BigDecimal fee(MemberType type, long daysAfterDue) {
        return loanFor(type).calculateFee(type.feePolicy(), DUE.plusDays(daysAfterDue));
    }

    @ParameterizedTest(name = "standard member, {0} days after the due date: ${1}")
    @CsvSource({
        "-21, 0.00",   // the day it was borrowed
        "-1, 0.00",    // the day before it is due
        "0, 0.00",     // the due date itself is not late
        "1, 0.25",     // first late day
        "2, 0.50",
        "39, 9.75",    // last day below the cap
        "40, 10.00",   // reaches the cap exactly
        "41, 10.00",   // stays at the cap
        "400, 10.00",
    })
    void standardFee(long daysAfterDue, String expected) {
        assertEquals(new BigDecimal(expected), fee(MemberType.STANDARD, daysAfterDue));
    }

    @ParameterizedTest(name = "student, {0} days after the due date: ${1}")
    @CsvSource({
        "0, 0.00",
        "1, 0.00",     // grace day 1
        "2, 0.00",     // grace day 2
        "3, 0.10",     // first charged day
        "4, 0.20",
        "101, 9.90",   // last day below the cap
        "102, 10.00",  // reaches the cap exactly
        "103, 10.00",
        "1000, 10.00",
    })
    void studentFee(long daysAfterDue, String expected) {
        assertEquals(new BigDecimal(expected), fee(MemberType.STUDENT, daysAfterDue));
    }

    @ParameterizedTest(name = "{0} borrowing limit is {1}")
    @CsvSource({"STANDARD, 5", "STUDENT, 8"})
    void borrowingLimits(MemberType type, int limit) {
        Member member = new Member("M1", "Ana", "a@x.com", type, false, new ReadingPreferences());
        assertEquals(limit, member.getBorrowLimit());
    }
}
