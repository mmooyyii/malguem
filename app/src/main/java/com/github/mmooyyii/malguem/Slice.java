package com.github.mmooyyii.malguem;

import java.util.Objects;

public class Slice {
    Long offset; // 负数是后缀 range (从文件尾倒数); long 是为了 2GB 以上的包
    Integer size;


    public String to_string() {
        if (offset < 0 && size == null) {
            return String.valueOf(offset);
        }
        if (size == null) {
            return offset + "-";
        }
        return offset + "-" + (offset + size - 1);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Slice slice = (Slice) o;
        if (!Objects.equals(offset, slice.offset)) return false;
        return Objects.equals(size, slice.size);
    }

    @Override
    public int hashCode() {
        int result = offset != null ? offset.hashCode() : 0;
        result = 31 * result + (size != null ? size.hashCode() : 0);
        return result;
    }
}
