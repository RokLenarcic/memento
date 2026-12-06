package memento.mount;

import clojure.lang.*;

public final class WrappedFn extends RestFn {
    private final IFn f;
    private final IFn retFn;
    private final IFn retExFn;

    public WrappedFn(IFn f, IFn retFn, IFn retExFn) {
        this.f = f;
        this.retFn = retFn;
        this.retExFn = retExFn;
    }

    @Override
    public int getRequiredArity() {
        return 0;
    }

    @Override
    protected Object doInvoke(Object args) {
        return applyTo((ISeq) args);
    }

    @Override
    public Object applyTo(ISeq arglist) {
        if (retExFn == null) {
            Object res = f instanceof RestFn ? f.applyTo(arglist) : AFn.applyToHelper(f, arglist);
            return retFn.invoke(arglist, res);
        }
        try {
            Object res = f instanceof RestFn ? f.applyTo(arglist) : AFn.applyToHelper(f, arglist);
            return retFn == null ? res : retFn.invoke(arglist, res);
        } catch (Throwable t) {
            Throwable transformed = (Throwable) retExFn.invoke(arglist, t);
            throw Util.sneakyThrow(transformed == null ? t : transformed);
        }
    }
}
