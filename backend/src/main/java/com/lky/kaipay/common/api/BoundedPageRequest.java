package com.lky.kaipay.common.api;

import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.util.List;

/** Bound database result materialization at the HTTP boundary. */
public final class BoundedPageRequest {
    private BoundedPageRequest() {}
    public static PageRequest of(int page, int size) { return of(page, size, Sort.unsorted()); }
    /**
     * Sorts by an allowed field only. Any other name fails in the query, or reveals the order of a field that is not shown.
     * The id comes last, because rows with equal values could otherwise change places between two pages.
     */
    public static PageRequest of(int page, int size, String sortBy, String direction, List<String> allowed) {
        if (!allowed.contains(sortBy)) {
            throw new InvalidRequestException(ErrorCode.INVALID_PARAMETER, "sortBy must be one of: " + String.join(", ", allowed));
        }
        Sort sort = Sort.by(sortBy, "id");
        return of(page, size, direction.equalsIgnoreCase("asc") ? sort.ascending() : sort.descending());
    }
    private static PageRequest of(int page, int size, Sort sort) {
        if (page < 0 || size < 1 || size > 100) {
            throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page must be non-negative and size must be between 1 and 100");
        }
        // JPA counts the rows before a page as an int.
        if ((long) page * size > Integer.MAX_VALUE) {
            throw new InvalidRequestException(ErrorCode.PAGE_OUT_OF_RANGE, "Page is too large");
        }
        return PageRequest.of(page, size, sort);
    }
}
