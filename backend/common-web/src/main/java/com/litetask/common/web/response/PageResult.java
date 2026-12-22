package com.litetask.common.web.response;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

/**
 * Generic paginated result wrapper returned by list endpoints.
 * <p>
 * Carries the items of the current page together with paging metadata: {@code page} and
 * {@code size} describe the current request, {@code total} the number of items across all pages,
 * and {@code totalPages}/{@code hasNext} the derived navigation state. Use {@link #of} to build an
 * instance; the fields can also be populated via the generated builder.
 */
@Schema(description = "Paginated result")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PageResult<T> {
    @Schema(description = "Items in the current page")
    private List<T> items;
    @Schema(description = "Current page number, starting from 1")
    private int page;
    @Schema(description = "Requested page size")
    private int size;
    @Schema(description = "Total item count")
    private long total;
    @Schema(description = "Total page count")
    private int totalPages;
    @Schema(description = "Whether another page is available")
    private boolean hasNext;

    /**
     * Builds a {@link PageResult}, deriving {@code totalPages} and {@code hasNext} from
     * {@code total} and {@code size}.
     *
     * @param items the items in the current page
     * @param page  the current page number, starting from 1
     * @param size  the requested page size
     * @param total the total number of items across all pages
     * @param <T>   the item type
     * @return a fully-populated page result
     */
    public static <T> PageResult<T> of(List<T> items, int page, int size, long total) {
        int totalPages = (int) Math.ceil((double) total / size);
        boolean hasNext = page < totalPages;
        return PageResult.<T>builder()
                .items(items)
                .page(page)
                .size(size)
                .total(total)
                .totalPages(totalPages)
                .hasNext(hasNext)
                .build();
    }
}
