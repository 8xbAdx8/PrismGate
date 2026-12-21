package com.prismgate.gateway.dataplane;

import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pre-TTFT 流式首帧剥离桥接器（100% 符合 Reactive Streams 背压规范，零 ByteBuf 泄漏）。
 * <p>
 * 工作机制：
 * 1. 订阅上游 Flux<DataBuffer> 后仅发送 request(1)，在拿到第一帧有效数据之前保持下游响应未提交；
 * 2. 若首帧到达前发生错误（建连失败、429/5xx、Pre-TTFT 超时）或空流，立即以错误完成 readyMono，
 *    使调用方可以无感切换至备选渠道；
 * 3. 一旦收到第一帧有效 DataBuffer，完成 readyMono 并交付一个可被 writeAndFlushWith 直接订阅的 Flux，
 *    下游订阅后先收到首帧，随后所有 request(n) 与 cancel() 100% 零拷贝直通上游 Subscription。
 */
final class PreTtftStreamSplitter implements Subscriber<DataBuffer>, Publisher<DataBuffer> {

    private final Sinks.One<Flux<DataBuffer>> readySink = Sinks.one();
    private final AtomicBoolean downstreamSubscribed = new AtomicBoolean(false);

    private volatile Subscription upstream;
    private volatile Subscriber<? super DataBuffer> downstream;

    private DataBuffer firstBuffer;
    private boolean firstEmittedToDownstream = false;
    private boolean upstreamCompleted = false;
    private Throwable upstreamError = null;
    private boolean readyResolved = false;
    private boolean cancelled = false;

    private PreTtftStreamSplitter() {
    }

    static Mono<Flux<DataBuffer>> awaitFirstChunk(Flux<DataBuffer> source) {
        return Mono.defer(() -> {
            PreTtftStreamSplitter splitter = new PreTtftStreamSplitter();
            source.subscribe(splitter);
            return splitter.readySink.asMono()
                    .doOnCancel(splitter::cancelBeforeSubscribe);
        });
    }

    @Override
    public void onSubscribe(Subscription s) {
        boolean shouldCancel = false;
        synchronized (this) {
            if (this.cancelled) {
                shouldCancel = true;
            } else {
                this.upstream = s;
            }
        }
        if (shouldCancel) {
            s.cancel();
        } else {
            // 仅拉取首帧，保证在下游订阅前上游不会吐出第 2 帧
            s.request(1);
        }
    }

    @Override
    public void onNext(DataBuffer buffer) {
        Subscriber<? super DataBuffer> target = null;
        boolean triggerReady = false;
        boolean discard = false;

        synchronized (this) {
            if (cancelled) {
                discard = true;
            } else if (!readyResolved) {
                this.firstBuffer = buffer;
                this.readyResolved = true;
                triggerReady = true;
            } else if (downstream != null && firstEmittedToDownstream) {
                target = downstream;
            } else {
                discard = true;
            }
        }

        if (discard) {
            DataBufferUtils.release(buffer);
            return;
        }
        if (triggerReady) {
            readySink.tryEmitValue(Flux.from(this));
            return;
        }
        if (target != null) {
            target.onNext(buffer);
        }
    }

    @Override
    public void onError(Throwable t) {
        Subscriber<? super DataBuffer> target = null;
        boolean failReady = false;

        synchronized (this) {
            if (cancelled) {
                return;
            }
            if (!readyResolved) {
                this.readyResolved = true;
                failReady = true;
            } else if (downstream != null && firstEmittedToDownstream) {
                target = downstream;
            } else {
                this.upstreamError = t;
            }
        }

        if (failReady) {
            readySink.tryEmitError(t);
        } else if (target != null) {
            target.onError(t);
        }
    }

    @Override
    public void onComplete() {
        Subscriber<? super DataBuffer> target = null;
        boolean completeEmptyBeforeFirst = false;

        synchronized (this) {
            if (cancelled) {
                return;
            }
            if (!readyResolved) {
                this.readyResolved = true;
                completeEmptyBeforeFirst = true;
            } else if (downstream != null && firstEmittedToDownstream) {
                target = downstream;
            } else {
                this.upstreamCompleted = true;
            }
        }

        if (completeEmptyBeforeFirst) {
            readySink.tryEmitEmpty();
        } else if (target != null) {
            target.onComplete();
        }
    }

    @Override
    public void subscribe(Subscriber<? super DataBuffer> actual) {
        if (!downstreamSubscribed.compareAndSet(false, true)) {
            actual.onError(new IllegalStateException("PreTtftStreamSplitter 仅支持单次下游订阅"));
            return;
        }

        synchronized (this) {
            this.downstream = actual;
        }

        actual.onSubscribe(new Subscription() {
            @Override
            public void request(long n) {
                if (n <= 0) {
                    return;
                }
                DataBuffer toEmitFirst = null;
                Throwable deferredErr = null;
                boolean deferredComplete = false;
                long upstreamRequest = 0;

                synchronized (PreTtftStreamSplitter.this) {
                    if (cancelled) {
                        return;
                    }
                    if (!firstEmittedToDownstream && firstBuffer != null) {
                        toEmitFirst = firstBuffer;
                        firstBuffer = null;
                        firstEmittedToDownstream = true;
                        deferredErr = upstreamError;
                        deferredComplete = upstreamCompleted;
                        if (deferredErr == null && !deferredComplete) {
                            upstreamRequest = (n == Long.MAX_VALUE) ? Long.MAX_VALUE : (n - 1);
                        }
                    } else {
                        upstreamRequest = n;
                    }
                }

                if (toEmitFirst != null) {
                    actual.onNext(toEmitFirst);
                    if (deferredErr != null) {
                        actual.onError(deferredErr);
                        return;
                    }
                    if (deferredComplete) {
                        actual.onComplete();
                        return;
                    }
                }

                if (upstreamRequest > 0) {
                    Subscription s = upstream;
                    if (s != null) {
                        s.request(upstreamRequest);
                    }
                }
            }

            @Override
            public void cancel() {
                cancelAll();
            }
        });
    }

    private void cancelBeforeSubscribe() {
        if (!downstreamSubscribed.get()) {
            cancelAll();
        }
    }

    private void cancelAll() {
        DataBuffer toRelease;
        Subscription s;
        synchronized (this) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            toRelease = firstBuffer;
            firstBuffer = null;
            s = upstream;
        }
        if (toRelease != null) {
            DataBufferUtils.release(toRelease);
        }
        if (s != null) {
            s.cancel();
        }
    }
}
