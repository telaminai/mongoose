package com.telamin.mongoose.dispatch;

/** Lab only: one independent binary request per turn, handed off outside transport callbacks. */
public interface InlineBinary {
    java.util.function.Function<Object,Object> PASS = java.util.function.Function.identity();
}
