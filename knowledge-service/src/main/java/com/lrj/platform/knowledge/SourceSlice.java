package com.lrj.platform.knowledge;

/** 抽取单元内部的 UTF-16 半开区间。 */
record SourceSlice(int from,int to) {
    SourceSlice {
        if (from < 0 || to <= from) throw new IllegalArgumentException("invalid source slice");
    }
}
