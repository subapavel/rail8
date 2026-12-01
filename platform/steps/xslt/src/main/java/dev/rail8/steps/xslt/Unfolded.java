package dev.rail8.steps.xslt;

import java.util.function.UnaryOperator;
import net.sf.saxon.expr.Expression;
import net.sf.saxon.expr.StaticContext;
import net.sf.saxon.expr.SystemFunctionCall;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.expr.parser.ExpressionVisitor;
import net.sf.saxon.functions.ScalarSystemFunction;
import net.sf.saxon.functions.registry.XPath31FunctionSet;
import net.sf.saxon.om.Item;
import net.sf.saxon.value.AtomicValue;
import net.sf.saxon.value.StringValue;

/**
 * A call on one argument that the processor never folds into a constant at the build: it is evaluated only when the
 * expression around it is, and then gives {@code then} applied to the string value of its argument.
 */
final class Unfolded extends ScalarSystemFunction {
    private final UnaryOperator<String> then;

    private Unfolded(UnaryOperator<String> then) {
        this.then = then;
    }

    /** {@code argument} in such a call, compiled in {@code context}. */
    static Expression call(Expression argument, StaticContext context, UnaryOperator<String> then) {
        Unfolded function = new Unfolded(then);
        function.setDetails(XPath31FunctionSet.getInstance().getFunctionDetails("string", 1));
        function.setArity(1);
        function.setRetainedStaticContext(context.makeRetainedStaticContext());
        return function.makeFunctionCall(argument);
    }

    @Override
    public AtomicValue evaluate(Item arg, XPathContext context) {
        return new StringValue(then.apply(arg.getStringValue()));
    }

    @Override
    public Expression makeFunctionCall(Expression... arguments) {
        SystemFunctionCall call = new SystemFunctionCall(this, arguments) {
            @Override
            public Expression preEvaluate(ExpressionVisitor visitor) {
                return this;
            }
        };
        call.setRetainedStaticContext(getRetainedStaticContext());
        return call;
    }
}
