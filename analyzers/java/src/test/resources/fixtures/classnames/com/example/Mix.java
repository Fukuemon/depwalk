package com.example;

import java.util.function.Supplier;

public enum Mix {
    A {
        void constantA() {
            Object o = new Object() {
                void insideA() {}
            };
        }
    },
    B,
    EMPTY { },
    C {
        void constantC() {
            class Loc {
                void insideLocal() {}
            }
        }
    },
    D(new Object() { void argumentD() {} }) {
        void constantD() {}
    },
    E(Deferred.id(new Object() { void deferredArgumentE() {} })) {
        void constantE() {}
    };

    Mix() {
    }

    Mix(Object o) {}

    static final Runnable R = new Runnable() {
        public void run() {}

        void staticField() {}
    };

    Supplier<Object> s = () -> new Object() { void fieldLambda() {} };

    void method() {
        new Thread(new Runnable() {
            public void run() {}

            void threadArgument() {}
        });
    }

    enum Inner {
        X { void nestedX() {} },
        Y { void nestedY() {} }
    }
}

/** javac が、呼び出しの引数のうち後から型を付ける形。クラス名の番号が、ソースの順と変わる。 */
class Deferred {
    static <T> T id(T t) {
        return t;
    }

    static String str(Object o) {
        return "";
    }

    static void pair(Object a, Object b) {}

    static void supply(Supplier<?> a, Object b) {}

    static class Box<T> {
        Box() {}

        Box(Object a) {}

        Box(Object a, Object b) {}
    }

    static class Outer {
        class Inner {
            Inner(Object a) {}

            Inner(Object a, Object b) {}
        }
    }

    static Outer make(Object o) {
        return new Outer();
    }

    void lambda() {
        supply(() -> new Object() { void lambdaFirst() {} }, new Object() { void afterLambda() {} });
    }

    void invocation() {
        pair(str(new Object() { void invocationFirst() {} }), new Object() { void afterInvocation() {} });
    }

    void explicitTypeArgument() {
        pair(Deferred.<Object>id(new Object() { void explicitFirst() {} }), new Object() { void afterExplicit() {} });
    }

    void diamond() {
        pair(new Box<>() { private void diamondFirst() {} }, new Object() { void afterDiamond() {} });
    }

    void parentheses() {
        pair((new Object() { void parenthesizedFirst() {} }), new Object() { void afterParentheses() {} });
    }

    void conditional(boolean c) {
        pair(c ? new Object() { void conditionalFirst() {} } : null, new Object() { void afterConditional() {} });
    }

    void switchExpression(int i) {
        pair(switch (i) {
            default -> new Object() { void switchFirst() {} };
        }, new Object() { void afterSwitch() {} });
    }

    void cast() {
        pair((Object) id(new Object() { void castFirst() {} }), new Object() { void afterCast() {} });
    }

    void nested() {
        pair(id(two(id(new Object() { void nestedDeferred() {} }), new Object() { void nestedDirect() {} })),
                new Object() { void nestedOuter() {} });
    }

    static Object two(Object a, Object b) {
        return a;
    }

    void receiver() {
        new StringBuilder()
                .append(id(new Object() { void inReceiver() {} }))
                .append(new Object() { void inArgument() {} });
    }

    void constructorArguments() {
        new Box<Object>(id(new Object() { void constructorDeferred() {} }), new Object() { void constructorDirect() {} }) {
            void constructorBody() {}
        };
    }

    void diamondBody() {
        Box<Object> box = new Box<>(id(new Object() { void diamondArgument() {} })) { private void diamondBodyMember() {} };
    }

    void enclosingInstance() {
        make(new Object() { void enclosing() {} }).new Inner(id(new Object() { void enclosedDeferred() {} }));
    }

    static class Sub extends Outer.Inner {
        Sub() {
            make(new Object() { void superQualifier() {} })
                    .super(id(new Object() { void superDeferred() {} }), new Object() { void superDirect() {} });
        }
    }

    static class Chained {
        Chained() {
            this(id(new Object() { void thisDeferred() {} }), new Object() { void thisDirect() {} });
        }

        Chained(Object a, Object b) {}
    }

    static class Locals {
        void method() {
            supply(() -> {
                class Same {
                    void deferredLocal() {}
                }
                return null;
            }, null);
            {
                class Same {
                    void laterLocal() {}
                }
            }
        }
    }

    static class DiamondNested2<T> {
        DiamondNested2(Object o) {}

        void method() {
            new DiamondNested2<>(new DiamondNested2<>(null) {
                private void inner() {}
            }) {
                private void outer() {}
            };
            new Object() {
                void tail() {}
            };
        }
    }

    static class DiamondNested2WithDeferred<T> {
        DiamondNested2WithDeferred(Object o) {}

        void method() {
            new DiamondNested2WithDeferred<>(id(new Object() {
                void inner() {}
            })) {
                private void outer() {}
            };
            new Object() {
                void tail() {}
            };
        }
    }

    static class DiamondNested3<T> {
        DiamondNested3(Object o) {}

        void method() {
            new DiamondNested3<>(new DiamondNested3<>(new DiamondNested3<>(null) {
                private void level1() {}
            }) {
                private void level2() {}
            }) {
                private void level3() {}
            };
            new Object() {
                void tail() {}
            };
        }
    }

    static class DiamondNested3WithDeferred<T> {
        DiamondNested3WithDeferred(Object o) {}

        void method() {
            new DiamondNested3WithDeferred<>(new DiamondNested3WithDeferred<>(id(new Object() {
                void inner() {}
            })) {
                private void mid() {}
            }) {
                private void outer() {}
            };
            new Object() {
                void tail() {}
            };
        }
    }
}

class CollidedEnum$1 {
    void namedTop() {}
}

enum CollidedEnum {
    A {
        void constantA() {}
    }
}

class CollidedLocal$1Loc {
    void namedTop() {}
}

class CollidedLocal {
    void method() {
        class Loc {
            void localMethod() {}
        }
    }
}

class CollidedNested$1$1 {
    void namedTop() {}
}

class CollidedNested {
    Object outer = new Object() {
        Object inner = new Object() {
            void nestedMethod() {}
        };
    };
}
