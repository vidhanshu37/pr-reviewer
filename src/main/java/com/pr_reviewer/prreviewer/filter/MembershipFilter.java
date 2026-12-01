package com.pr_reviewer.prreviewer.filter;

public interface  MembershipFilter {
    boolean add(String key);

    boolean mightContain(String key);

    default boolean remove(String key) {
        throw new UnsupportedOperationException("remove not supported");
    }

    long size();
}
