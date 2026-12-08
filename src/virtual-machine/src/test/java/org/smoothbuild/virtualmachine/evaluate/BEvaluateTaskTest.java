package org.smoothbuild.virtualmachine.evaluate;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.Collections.nCopies;
import static java.util.Collections.synchronizedList;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.smoothbuild.common.collect.List.list;
import static org.smoothbuild.common.collect.Map.map;
import static org.smoothbuild.common.collect.Result.ok;
import static org.smoothbuild.common.log.base.Level.ERROR;
import static org.smoothbuild.common.log.base.Level.FATAL;
import static org.smoothbuild.common.log.base.Log.fatal;
import static org.smoothbuild.common.log.base.Origin.DISK;
import static org.smoothbuild.common.log.base.Origin.EXECUTION;
import static org.smoothbuild.common.log.location.Locations.unknownLocation;
import static org.smoothbuild.common.log.report.Report.report;
import static org.smoothbuild.common.schedule.Scheduler.LABEL;
import static org.smoothbuild.common.schedule.Tasks.argument;
import static org.smoothbuild.common.testing.AwaitHelper.await;
import static org.smoothbuild.virtualmachine.VmConstants.VM_EVALUATE;
import static org.smoothbuild.virtualmachine.VmConstants.VM_LABEL;

import com.google.common.base.Splitter;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.smoothbuild.common.base.Hash;
import org.smoothbuild.common.collect.List;
import org.smoothbuild.common.collect.Map;
import org.smoothbuild.common.collect.Maybe;
import org.smoothbuild.common.concurrent.Promise;
import org.smoothbuild.common.log.base.Level;
import org.smoothbuild.common.log.base.Origin;
import org.smoothbuild.common.log.report.Report;
import org.smoothbuild.common.log.report.Trace;
import org.smoothbuild.common.log.report.TraceLine;
import org.smoothbuild.common.schedule.Output;
import org.smoothbuild.common.schedule.Scheduler;
import org.smoothbuild.common.testing.TestReporter;
import org.smoothbuild.virtualmachine.VmConfig;
import org.smoothbuild.virtualmachine.bytecode.BytecodeFactory;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BCall;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BExpr;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BInt;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BInvoke;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BLambda;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BMethod;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BString;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BTuple;
import org.smoothbuild.virtualmachine.bytecode.expr.base.BValue;
import org.smoothbuild.virtualmachine.bytecode.kind.base.BType;
import org.smoothbuild.virtualmachine.bytecode.load.NativeMethodLoader;
import org.smoothbuild.virtualmachine.dagger.VmTestContext;
import org.smoothbuild.virtualmachine.evaluate.base.BRefInliner;
import org.smoothbuild.virtualmachine.evaluate.base.DebugSymbols;
import org.smoothbuild.virtualmachine.evaluate.cache.CachingOperatorEvaluator;
import org.smoothbuild.virtualmachine.evaluate.evaluator.BOperationEvaluator;
import org.smoothbuild.virtualmachine.evaluate.job.Job;
import org.smoothbuild.virtualmachine.evaluate.job.JobContext;
import org.smoothbuild.virtualmachine.evaluate.plugin.Container;
import org.smoothbuild.virtualmachine.evaluate.plugin.NativeApi;
import org.smoothbuild.virtualmachine.testing.func.nativ.AddInts;
import org.smoothbuild.virtualmachine.testing.func.nativ.ConcatStrings;
import org.smoothbuild.virtualmachine.testing.func.nativ.Equals;
import org.smoothbuild.virtualmachine.testing.func.nativ.ReturnOnlyArgument;

public class BEvaluateTaskTest extends VmTestContext {
  public static final ConcurrentHashMap<String, AtomicInteger> COUNTERS = new ConcurrentHashMap<>();
  public static final ConcurrentHashMap<String, CountDownLatch> COUNTDOWNS =
      new ConcurrentHashMap<>();

  @Nested
  class _laziness {
    @Nested
    class _task_execution {
      @Test
      void learning_test() throws Exception {
        // This test makes sure that it is possible to detect Task creation using a mock.
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));

        evaluate(bEvaluate(nativeMethodLoader), invoke);

        assertThat(MEMOIZED).contains(testName);
      }

      @Test
      void no_task_is_executed_for_lambda_arg_that_is_not_used() throws Exception {
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));
        var lambda = bLambda(list(bStringType()), bInt(7));
        var call = bCall(lambda, invoke);

        evaluate(bEvaluate(nativeMethodLoader), call);

        assertThat(MEMOIZED).doesNotContain(testName);
      }

      @Test
      void no_task_is_executed_for_lambda_arg_that_is_passed_to_lambda_where_it_is_not_used()
          throws Exception {
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));
        var innerLambda = bLambda(list(bStringType()), bInt(7));
        var outerLambda = bLambda(list(bStringType()), bCall(innerLambda, bRef(bStringType(), 1)));
        var call = bCall(outerLambda, invoke);

        evaluate(bEvaluate(nativeMethodLoader), call);

        assertThat(MEMOIZED).doesNotContain(testName);
      }

      @Test
      void task_for_lambda_arg_that_is_used_twice_is_executed_only_once() throws Exception {
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));
        var type = bStringType();
        var lambda = bLambda(list(type), bConstructTuple(bRef(type, 1), bRef(type, 1)));
        var call = bCall(lambda, invoke);

        evaluate(bEvaluate(nativeMethodLoader), call);

        assertThat(MEMOIZED.stream().filter(x -> x.equals(testName)).toList()).hasSize(1);
      }

      @Test
      void if_else_is_not_evaluated_when_condition_is_true() throws Exception {
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));
        var if_ = bIf(bBool(true), bString("then"), invoke);

        evaluate(bEvaluate(nativeMethodLoader), if_);

        assertThat(MEMOIZED).doesNotContain(testName);
      }

      @Test
      void if_then_is_not_evaluated_when_condition_is_false() throws Exception {
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));
        var if_ = bIf(bBool(false), invoke, bString("else"));

        evaluate(bEvaluate(nativeMethodLoader), if_);

        assertThat(MEMOIZED).doesNotContain(testName);
      }

      @Test
      void switch_handler_that_is_not_taken_is_not_evaluated() throws Exception {
        var testName = detectEnclosingMethodName();
        var nativeMethodLoader = nativeMethodLoaderThatAlwaysLoadsMemoizeString();
        var invoke = bInvoke(bStringType(), bMethodTuple(), bTuple(bString(testName)));
        var lambda = bLambda(list(bStringType()), invoke);
        var variant = bVariant(bVariantType(), 1, bInt());
        var switch_ = bSwitch(variant, bConstructTuple(lambda, bi2sLambda()));

        evaluate(bEvaluate(nativeMethodLoader), switch_);

        assertThat(MEMOIZED).doesNotContain(testName);
      }
    }

    @Nested
    class _job {
      @Test
      void learning_test() throws Exception {
        // Learning test verifies that job creation is counted also inside lambda body.
        var bInt = bInt(7);
        var lambda = bLambda(bConstructArray(bInt));
        var call = bCall(lambda);

        var countingJobContext = provideCountingJobContext();
        var countingBEvaluate = new BEvaluateTask(countingJobContext);
        assertThat(evaluate(countingBEvaluate, call).get().get()).isEqualTo(bArray(bInt));

        assertThat(requireNonNull(countingJobContext.counters().get(bInt)).intValue())
            .isEqualTo(1);
      }

      @Test
      void job_for_unused_lambda_arg_is_created_but_not_jobs_for_its_dependencies()
          throws Exception {
        var lambda = bLambda(list(bBoolArrayType()), bInt(7));
        var bBool = bBool();
        var call = bCall(lambda, bConstructArray(bBool));

        var countingJobContext = provideCountingJobContext();
        var countingBEvaluate = new BEvaluateTask(countingJobContext);
        assertThat(evaluate(countingBEvaluate, call).get().get()).isEqualTo(bInt(7));

        assertThat(countingJobContext.counters().get(bBool)).isNull();
      }
    }
  }

  @Nested
  class _evaluation {
    @Nested
    class _values {
      @Test
      void array() throws Exception {
        assertThat(evaluate(bArray(bInt(7)))).isEqualTo(bArray(bInt(7)));
      }

      @Test
      void blob() throws Exception {
        assertThat(evaluate(bBlob(7))).isEqualTo(bBlob(7));
      }

      @Test
      void bool() throws Exception {
        assertThat(evaluate(bBool(true))).isEqualTo(bBool(true));
      }

      @Test
      void choice() throws Exception {
        var type = bVariantType(bStringType(), bIntType());
        var variant = bVariant(type, bInt(0), bString("7"));
        assertThat(evaluate(variant)).isEqualTo(variant);
      }

      @Test
      void int_() throws Exception {
        assertThat(evaluate(bInt(8))).isEqualTo(bInt(8));
      }

      @Test
      void string() throws Exception {
        assertThat(evaluate(bString("abc"))).isEqualTo(bString("abc"));
      }

      @Test
      void tuple() throws Exception {
        assertThat(evaluate(bTuple(bInt(7)))).isEqualTo(bTuple(bInt(7)));
      }
    }

    @Nested
    class _operation {
      @Nested
      class _call {
        @Test
        void lambda_without_arguments() throws Exception {
          var lambda = bLambda(bInt(7));
          var call = bCall(lambda);
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_with_single_argument_passed_inside_tuple() throws Exception {
          var lambda = bIntIdLambda();
          var call = bCallWithArguments(lambda, bTuple(bInt(7)));
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_with_single_argument_passed_inside_constructTuple() throws Exception {
          var lambda = bIntIdLambda();
          var call = bCallWithArguments(lambda, bConstructTuple(bInt(7)));
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_with_single_argument_passed_as_expression_that_evaluates_to_tuple()
            throws Exception {
          var lambda = bIntIdLambda();
          var call = bCallWithArguments(lambda, bArrayGet(bConstructArray(bTuple(bInt(7))), 0));
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_passed_as_argument() throws Exception {
          var paramLambda = bLambda(bInt(7));
          var paramLambdaType = paramLambda.evaluationType();
          var outerLambda = bLambda(list(paramLambdaType), bCall(bRef(paramLambdaType, 1)));
          var call = bCall(outerLambda, paramLambda);
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_returned_from_call() throws Exception {
          var innerLambda = bLambda(bInt(7));
          var outerLambda = bLambda(innerLambda);
          var call = bCall(bCall(outerLambda));
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_returning_param_of_enclosing_lambda() throws Exception {
          var innerLambda = bLambda(bRef(bIntType(), 2));
          var outerLambda = bLambda(list(bIntType()), innerLambda);
          var callToOuter = bCall(outerLambda, bInt(17));
          var callToInnerReturnedByOuter = bCall(callToOuter);
          assertThat(evaluate(callToInnerReturnedByOuter)).isEqualTo(bInt(17));
        }

        @Test
        void lambda_returning_value_from_environment_that_references_another_environment()
            throws Exception {
          var innerLambda = bLambda(bRef(bIntType(), 2));
          var middleLambda = bLambda(list(bIntType()), innerLambda);
          var outerLambda = bLambda(list(bIntType()), bCall(middleLambda, bRef(bIntType(), 1)));
          var middleReturnedByOuter = bCall(outerLambda, bInt(17));
          assertThat(evaluate(bCall(middleReturnedByOuter))).isEqualTo(bInt(17));
        }

        @Test
        void recursive_call_calculating_fibonacci_number() throws Exception {
          /*
           * fibonacci(int n1, int n2, int index)
           * if (index == 1) {
           *   return n1;
           * } else {
           *   return fibonacci(n2, n1 + n2, index - 1);
           * }
           */
          List<BType> paramTypes = list(bIntType(), bIntType(), bIntType());
          var fibonacci = bLambda(
              paramTypes,
              bIf(
                  bCall(equalIntsBLambda(), bRef(3), bInt(1)),
                  bRef(1),
                  bCall(
                      bRef(bLambdaType(paramTypes, bIntType()), 0),
                      bRef(2),
                      bCall(addIntsBLambda(), bRef(1), bRef(2)),
                      bCall(addIntsBLambda(), bRef(3), bInt(-1)))));

          var fibonacci7 = bCall(fibonacci, bInt(1), bInt(2), bInt(7));
          assertThat(evaluate(fibonacci7)).isEqualTo(bInt(21));
        }

        @Test
        void recursive_call_that_is_infinite_causes_error() throws Exception {
          var lambdaType = bLambdaType(list(bIntType()), bIntType());
          var recursiveCall = bCall(bRef(lambdaType, 0), bRef(bIntType(), 1));
          var lambda = bLambda(list(bIntType()), recursiveCall);
          var call = bCall(lambda, bInt(1));

          evaluate(bEvaluateTask(), call);

          assertReportsContains(
              provide().reporter().reports(), ERROR, "Expression depth limit (128) exceeded.");
        }

        private BLambda addIntsBLambda() throws IOException {
          var arguments = bConstructTuple(bRef(bIntType(), 1), bRef(bIntType(), 2));
          var body = bInvoke(bIntType(), AddInts.class, true, arguments);
          return bLambda(list(bIntType(), bIntType()), body);
        }

        private BLambda equalIntsBLambda() throws IOException {
          var arguments = bConstructTuple(bRef(bIntType(), 1), bRef(bIntType(), 2));
          var body = bInvoke(bBoolType(), Equals.class, true, arguments);
          return bLambda(list(bIntType(), bIntType()), body);
        }
      }

      @Test
      void constructTuple() throws Exception {
        var constructTuple = bConstructTuple(bInt(7));
        assertThat(evaluate(constructTuple)).isEqualTo(bTuple(bInt(7)));
      }

      @Test
      void expression_at_depth_limit_evaluates() throws Exception {
        assertThat(evaluate(nestedConstructTuples(127))).isNotNull();
      }

      @Test
      void expression_exceeding_depth_limit_causes_fatal_error() throws Exception {
        evaluate(bEvaluateTask(), nestedConstructTuples(128));

        assertReportsContains(
            provide().reporter().reports(), ERROR, "Expression depth limit (128) exceeded.");
      }

      @Test
      void constructVariant() throws Exception {
        var type = bVariantType(bStringType(), bIntType());
        var choose = bConstructVariant(type, bInt(0), bTupleGet(bConstructTuple(bString("7")), 0));
        assertThat(evaluate(choose)).isEqualTo(bVariant(type, 0, bString("7")));
      }

      private BExpr nestedConstructTuples(int nestingDepth) throws Exception {
        BExpr expr = bInt(7);
        for (int i = 1; i < nestingDepth; i++) {
          expr = bConstructTuple(expr);
        }
        return expr;
      }

      @Test
      void switch_() throws Exception {
        var type = bVariantType(bStringType(), bIntType());
        var variant = bVariant(type, bInt(0), bString("7"));
        var tupelizeString = bLambda(list(bStringType()), bConstructTuple(bRef(bStringType(), 1)));
        var intToTuple = bLambda(list(bIntType()), bTuple(bString("x")));
        var switch_ = bSwitch(variant, bConstructTuple(tupelizeString, intToTuple));
        assertThat(evaluate(switch_)).isEqualTo(bTuple(bString("7")));
      }

      @Test
      void if_with_true_condition() throws Exception {
        var if_ = bIf(bBool(true), bInt(1), bInt(2));
        assertThat(evaluate(if_)).isEqualTo(bInt(1));
      }

      @Test
      void if_with_false_condition() throws Exception {
        var if_ = bIf(bBool(false), bInt(1), bInt(2));
        assertThat(evaluate(if_)).isEqualTo(bInt(2));
      }

      @Test
      void invoke() throws Exception {
        var methodTuple = bMethodTuple();
        var invoke = bInvoke(bIntType(), methodTuple, bTuple(bInt(33)));
        var nativeMethodLoader = mock(NativeMethodLoader.class);
        when(nativeMethodLoader.load(eq(new BMethod(methodTuple))))
            .thenReturn(ok(BEvaluateTaskTest.class.getMethod(
                "returnIntParam", NativeApi.class, BTuple.class)));
        assertThat(evaluate(bEvaluate(nativeMethodLoader), invoke).get().get()).isEqualTo(bInt(33));
      }

      @Test
      void map() throws Exception {
        var array = bArray(bInt(1), bInt(4));
        var mapper = bLambda(list(bIntType()), bConstructTuple(bRef(bIntType(), 1)));
        var map = bMap(array, mapper);
        assertThat(evaluate(map)).isEqualTo(bArray(bTuple(bInt(1)), bTuple(bInt(4))));
      }

      @Test
      void map_with_empty_array() throws Exception {
        var map = bMap(bArray(bIntType()), bIntIdLambda());
        assertThat(evaluate(map)).isEqualTo(bArray(bIntType()));
      }

      @Test
      void fold() throws Exception {
        var arguments = bConstructTuple(bRef(bStringType(), 1), bRef(bStringType(), 2));
        var body = bInvoke(bStringType(), ConcatStrings.class, true, arguments);
        var folder = bLambda(list(bStringType(), bStringType()), body);

        var array = bArray(bString("a"), bString("b"), bString("c"));
        var initial = bString("0");

        var fold = bFold(array, initial, folder);
        assertThat(evaluate(fold)).isEqualTo(bString("0abc"));
      }

      @Test
      void fold_empty_array() throws Exception {
        var arguments = bConstructTuple(bRef(1), bRef(2));
        var body = bInvoke(bStringType(), ConcatStrings.class, true, arguments);
        var folder = bLambda(list(bStringType(), bStringType()), body);

        var array = bArray(bStringType());
        var initial = bString("0");

        var fold = bFold(array, initial, folder);
        assertThat(evaluate(fold)).isEqualTo(bString("0"));
      }

      @Test
      void constructArray() throws Exception {
        var bConstructArray = bConstructArray(bInt(7), bInt(8));
        assertThat(evaluate(bConstructArray)).isEqualTo(bArray(bInt(7), bInt(8)));
      }

      @Nested
      class _arrayGet {
        @Test
        void arrayGet() throws Exception {
          var array = bArray(bInt(10), bInt(11), bInt(12), bInt(13));
          var arrayGet = bArrayGet(array, bInt(2));
          assertThat(evaluate(arrayGet)).isEqualTo(bInt(12));
        }

        @Test
        void arrayGet_with_index_outside_of_bounds() throws Exception {
          var arrayGet = bArrayGet(bArray(bInt(10), bInt(11), bInt(12), bInt(13)), bInt(4));
          evaluate(bEvaluateTask(), arrayGet);
          if (!provide().reporter().reports().anyMatches(this::isResultWithIndexOutOfBoundsError)) {
            fail("Expected report ERROR caused by index out of bounds but got:\n"
                + provide().reporter());
          }
        }

        public boolean isResultWithIndexOutOfBoundsError(Report report) {
          return taskReportWith(report, ERROR, "Index (4) out of bounds. Array size = 4.");
        }

        @Test
        void arrayGet_with_index_negative() throws Exception {
          var arrayGet = bArrayGet(bArray(bInt(10), bInt(11), bInt(12), bInt(13)), bInt(-1));
          evaluate(bEvaluateTask(), arrayGet);
          var reporter = provide().reporter();
          if (!reporter.reports().anyMatches(this::isResultWithNegativeIndexError)) {
            fail("Expected report with ERROR caused by index out of bounds, but got:\n" + reporter);
          }
        }

        public boolean isResultWithNegativeIndexError(Report report) {
          return taskReportWith(report, ERROR, "Index (-1) out of bounds. Array size = 4.");
        }
      }

      @Nested
      class _reference {
        @Test
        void reference_referencing_lambda_param() throws Exception {
          var lambda = bLambda(list(bIntType()), bRef(bIntType(), 1));
          var call = bCall(lambda, bInt(7));
          assertThat(evaluate(call)).isEqualTo(bInt(7));
        }

        @Test
        void reference_inside_call_to_inner_lambda_referencing_param_of_enclosing_lambda()
            throws Exception {
          var innerLambda = bLambda(list(), bRef(bIntType(), 2));
          var outerLambda = bLambda(list(bIntType()), bCall(innerLambda));
          assertThat(evaluate(bCall(outerLambda, bInt(7)))).isEqualTo(bInt(7));
        }

        @Test
        void reference_inside_inner_lambda_referencing_param_of_enclosing_lambda()
            throws Exception {
          var innerLambda = bLambda(list(bIntType()), bRef(bIntType(), 3));
          var outerLambda = bLambda(list(bIntType()), innerLambda);
          var callOuter = bCall(outerLambda, bInt(7));
          var callInner = bCall(callOuter, bInt(8));

          assertThat(evaluate(callInner)).isEqualTo(bInt(7));
        }

        @Test
        void lambda_referencing_bound_value_from_caller_scope_is_reported() throws Exception {
          var evaluationType = bLambdaType(list(), bIntType());
          var invoke = bInvoke(
              evaluationType, ReturnLambdaWithRefOutsideOfBoundValuesSize.class, true, bTuple());
          var lambdaCallingMalformedLambda = bLambda(list(bIntType()), bCall(invoke));
          var call = bCall(lambdaCallingMalformedLambda, bInt(7));

          evaluate(bEvaluateTask(), call);

          assertReportsContains(
              provide().reporter().reports(),
              FATAL,
              "BRef index (1) is out of bounds. Bound values count is 1.");
        }

        public static class ReturnLambdaWithRefOutsideOfBoundValuesSize {
          public static BValue func(NativeApi nativeApi, BTuple args) throws Exception {
            var f = nativeApi.factory();
            var lambdaType = f.lambdaType(list(), f.intType());
            var three = f.int_(BigInteger.valueOf(1));
            return f.lambda(lambdaType, f.ref(f.intType(), three));
          }
        }

        @Test
        void regression_lambda_wrapped_inside_composite_value_passed_to_invoke_is_inlined()
            throws Exception {
          var innerLambda = bLambda(list(), bRef(bIntType(), 2));
          var outerLambda = bLambda(list(bIntType()), bTuple(innerLambda));
          var call = bCall(outerLambda, bInt(17));
          var invoke = bInvoke(
              outerLambda.evaluationType().result(),
              ReturnOnlyArgument.class,
              true,
              bConstructTuple(call));

          var returnedTuple = (BTuple) evaluate(invoke);
          var expectedTuple = bTuple(bLambda(list(), bInt(17)));
          assertThat(returnedTuple).isEqualTo(expectedTuple);
        }

        @Test
        void reference_with_index_out_of_bounds_causes_fatal() throws Exception {
          var lambda = bLambda(list(bIntType()), bRef(bIntType(), 2));
          var call = bCall(lambda, bInt(7));
          evaluate(bEvaluateTask(), call);
          var reports = provide().reporter().reports();
          assertReportsContains(
              reports,
              FATAL,
              "Vm inline Task failed with exception:\n"
                  + "org.smoothbuild.virtualmachine.evaluate.job.RefIndexOutOfBoundsException:"
                  + " BRef index (2) is out of bounds. Bound values count is 2.");
        }

        @Test
        void
            reference_with_eval_type_different_than_actual_environment_value_eval_type_causes_fatal()
                throws Exception {
          var lambda = bLambda(list(bBlobType()), bRef(bIntType(), 1));
          var call = bCall(lambda, bBlob());
          evaluate(bEvaluateTask(), call);
          var trace = trace("???", unknownLocation(), "???", unknownLocation());
          var fatal = fatal("Bound value at index 1 evaluationType is `Blob` but expected `Int`.");
          var expected = report(VM_LABEL.append(":schedule:ref"), trace, list(fatal));
          assertThat(provide().reporter().reports()).contains(expected);
        }
      }

      @Test
      void tupleGet() throws Exception {
        var tuple = bTuple(bInt(7));
        var tupleGet = bTupleGet(tuple, bInt(0));
        assertThat(evaluate(tupleGet)).isEqualTo(bInt(7));
      }
    }

    @Nested
    class _errors {
      @Test
      void task_throwing_runtime_exception_causes_fatal() throws Exception {
        var bEvaluate = bEvaluateTask();
        var expr = throwExceptionCall();
        evaluate(bEvaluate, expr);

        var reporter = provide().reporter();
        List<Report> reports = reporter.reports();
        if (!reports.anyMatches(this::reportWithFatalCausedByRuntimeException)) {
          fail("Expected FATAL report caused by ArithmeticException but got:\n===\n" + reporter
              + "\n===\n");
        }
      }

      private boolean reportWithFatalCausedByRuntimeException(Report r) {
        return reportWith(r, FATAL, "Native code thrown exception:\njava.lang.ArithmeticException");
      }

      private BCall throwExceptionCall() throws Exception {
        var lambdaType = bStringLambdaType();
        var invoke = bInvoke(lambdaType, ThrowException.class);
        return bCall(invoke);
      }

      public static class ThrowException {
        @SuppressWarnings("DoNotCallSuggester")
        public static BValue func(NativeApi nativeApi, BTuple args) {
          throw new ArithmeticException();
        }
      }

      @Test
      void evaluation_scheduler_that_throws_exception_is_detected() throws Exception {
        var expr = bConstructArray();
        var runtimeException = new RuntimeException();
        var scheduler = provide().scheduler();
        var cachingOperatorEvaluator =
            new CachingOperatorEvaluator(
                mock(), mock(), mock(), scheduler, provide().bytecodeFactory()) {
              @Override
              public Output<BValue> evaluate(
                  BOperationEvaluator<?> evaluator, BTuple subExprValues) {
                throw runtimeException;
              }
            };

        var bEvaluate = new BEvaluateTask(new JobContext(
            map(),
            provide().scheduler(),
            cachingOperatorEvaluator,
            provide().bytecodeFactory(),
            provide().bRefInliner(),
            provide().vmConfig()));

        evaluate(bEvaluate, expr);
        var fatal = fatal("Task execution failed with exception:", runtimeException);
        assertThat(provide().reporter().reports()).contains(report(LABEL, list(fatal)));
      }
    }
  }

  private static boolean taskReportWith(Report report, Level level, String messageStart) {
    var logs = report.logs();
    return logs.size() == 1
        && logs.get(0).level() == level
        && logs.get(0).message().startsWith(messageStart);
  }

  private static boolean reportWith(Report report, Level level, String messageStart) {
    var logs = report.logs();
    return logs.size() == 1
        && logs.get(0).level() == level
        && logs.get(0).message().startsWith(messageStart);
  }

  @Nested
  class _reporting {
    @Nested
    class _empty_trace {
      @Test
      void report_invoke_as_invoke_task() throws Exception {
        var invoke = bReturnAbcInvoke();
        assertTaskReport(invoke, "invoke", trace("???", unknownLocation()), EXECUTION);
      }

      @Test
      void report_constructTuple_as_constructTuple_task() throws Exception {
        var constructTuple = bConstructTuple(bInt(17));
        assertTaskReport(
            constructTuple, "constructTuple", trace("???", unknownLocation()), EXECUTION);
      }

      @Test
      void report_constructArray_as_constructArray_task() throws Exception {
        var constructArray = bConstructArray(bInt(17));
        assertTaskReport(
            constructArray, "constructArray", trace("???", unknownLocation()), EXECUTION);
      }

      @Test
      void report_arrayGet_as_arrayGet_task() throws Exception {
        var arrayGet = bArrayGet(bArray(bInt(17)), bInt(0));
        assertTaskReport(arrayGet, "arrayGet", trace("???", unknownLocation()), EXECUTION);
      }

      @Test
      void report_tupleGet_as_tupleGet_task() throws Exception {
        var tupleGet = bTupleGet(bTuple(bInt(17)), bInt(0));
        assertTaskReport(tupleGet, "tupleGet", trace("???", unknownLocation()), EXECUTION);
      }
    }

    @Nested
    class _with_traces {
      @Test
      void constructArray_inside_lambda_body() throws Exception {
        var constructArray = bConstructArray(bInt(17));
        var lambda = bLambda(constructArray);
        var lambdaAsExpr = bCall(bLambda(lambda));
        var call = bCall(lambdaAsExpr);
        var callLocation = location(alias().append("path"), 3);
        var debugSymbols = map(
            lambda.hash(),
            new DebugSymbols("lambda.hash()", unknownLocation()),
            call.hash(),
            new DebugSymbols("???", callLocation));
        assertTaskReport(
            call,
            debugSymbols,
            "constructArray",
            trace("???", unknownLocation(), "???", callLocation),
            EXECUTION);
      }

      @Test
      void constructArray_inside_lambda_body_that_is_called_from_other_lambda_body()
          throws Exception {
        var constructArray = bConstructArray(bInt(17));
        var lambda2 = bLambda(constructArray);
        var call2 = bCall(lambda2);
        var lambda1 = bLambda(call2);
        var call1 = bCall(lambda1);
        var call1Location = location(alias().append("path"), 1);
        var call2Location = location(alias().append("path"), 2);

        var debugSymbols = map(
            lambda1.hash(),
            new DebugSymbols("lambda1", unknownLocation()),
            lambda2.hash(),
            new DebugSymbols("lambda2", unknownLocation()),
            call1.hash(),
            new DebugSymbols("???", call1Location),
            call2.hash(),
            new DebugSymbols("???", call2Location));

        assertTaskReport(
            call1,
            debugSymbols,
            "constructArray",
            new Trace(new TraceLine(
                "???",
                unknownLocation(),
                new TraceLine("???", call2Location, new TraceLine("???", call1Location, null)))),
            EXECUTION);
      }
    }

    private void assertTaskReport(BExpr expr, String operationName, Trace trace, Origin origin) {
      evaluate(bEvaluateTask(), expr);
      var taskReport = report(VM_EVALUATE.append(":" + operationName), trace, origin, list());
      assertThat(provide().reporter().reports()).contains(taskReport);
    }

    private void assertTaskReport(
        BExpr expr,
        Map<Hash, DebugSymbols> debugSymbols,
        String operationName,
        Trace trace,
        Origin origin) {
      evaluate(bEvaluateTask(debugSymbols), expr);
      var taskReport = report(VM_EVALUATE.append(":" + operationName), trace, origin, list());
      assertThat(provide().reporter().reports()).contains(taskReport);
    }
  }

  @Nested
  class _parallelism {
    @Test
    void tasks_are_executed_in_parallel() throws Exception {
      var testName = detectEnclosingMethodName();
      var counterA = testName + "1";
      var counterB = testName + "2";
      var countdown = testName + "1";
      COUNTERS.put(counterA, new AtomicInteger(10));
      COUNTERS.put(counterB, new AtomicInteger(20));
      COUNTDOWNS.put(countdown, new CountDownLatch(2));
      var expr = bConstructArray(
          invokeExecuteCommands(testName, "INC2,COUNT1,WAIT1,GET1"),
          invokeExecuteCommands(testName, "INC1,COUNT1,WAIT1,GET2"));
      assertThat(evaluate(expr)).isEqualTo(bArray(bString("11"), bString("21")));
    }

    @Test
    void execution_waits_and_reuses_computation_with_equal_hash_that_is_being_executed()
        throws Exception {
      var testName = detectEnclosingMethodName();
      var counterName = testName + "1";
      COUNTERS.put(counterName, new AtomicInteger());
      var bExpr = bConstructArray(
          invokeExecuteCommands(testName, "INC1"),
          invokeExecuteCommands(testName, "INC1"),
          invokeExecuteCommands(testName, "INC1"),
          invokeExecuteCommands(testName, "INC1"));
      var reporter = provide().reporter();
      var bEvaluate = bEvaluateTask();
      assertThat(evaluate(bEvaluate, bExpr).get().get())
          .isEqualTo(bArray(bString("1"), bString("1"), bString("1"), bString("1")));

      verifyConstTasksOrigin(4, DISK, reporter);
    }

    private BInvoke invokeExecuteCommands(String testName, String commands) throws Exception {
      return invokeExecuteCommands(testName, commands, true);
    }

    private BInvoke invokeExecuteCommands(String testName, String commands, boolean isPure)
        throws Exception {
      var arguments = bTuple(bString(testName), bString(commands));
      return bInvoke(bStringType(), ExecuteCommands.class, isPure, arguments);
    }

    public static class ExecuteCommands {
      public static BValue func(NativeApi nativeApi, BTuple args) throws Exception {
        String name = ((BString) args.get(0)).toJavaString();
        String commands = ((BString) args.get(1)).toJavaString();
        int result = 0;
        for (String command : Splitter.on(",").split(commands)) {
          char index = command.charAt(command.length() - 1);
          final String nameAndIndex = name + index;
          var opcode = command.substring(0, command.length() - 1);
          switch (opcode) {
            case "GET" -> result = getCounter(nameAndIndex).get();
            case "INC" -> result = getCounter(nameAndIndex).incrementAndGet();
            case "COUNT" -> getCountDownLatch(nameAndIndex).countDown();
            case "WAIT" -> {
              try {
                if (!getCountDownLatch(nameAndIndex).await(20, SECONDS)) {
                  throw new RuntimeException();
                }
              } catch (InterruptedException e) {
                throw new RuntimeException(e);
              }
            }
            default -> throw new RuntimeException("Unknown command opcode: " + opcode);
          }
        }
        if (result == -1) {
          throw new RuntimeException("result not set.");
        }
        return nativeApi.factory().string(Integer.toString(result));
      }
    }
  }

  private static AtomicInteger getCounter(String nameAndIndex) {
    return requireNonNull(COUNTERS.get(nameAndIndex));
  }

  private static CountDownLatch getCountDownLatch(String nameAndIndex) {
    return requireNonNull(COUNTDOWNS.get(nameAndIndex));
  }

  private BValue evaluate(BExpr expr) {
    return evaluate(bEvaluateTask(), expr).get().get();
  }

  private Promise<Maybe<BValue>> evaluate(BEvaluateTask bEvaluateTask, BExpr expr) {
    var result = provide().scheduler().submit(bEvaluateTask, argument(expr));
    await().until(() -> result.toMaybe().isSome());
    return result;
  }

  public static BInt returnIntParam(NativeApi nativeApi, BTuple args) throws Exception {
    return (BInt) args.get(0);
  }

  private static NativeMethodLoader nativeMethodLoaderThatAlwaysLoadsMemoizeString()
      throws Exception {
    var nativeMethodLoader = mock(NativeMethodLoader.class);
    when(nativeMethodLoader.load(any()))
        .thenReturn(
            ok(BEvaluateTaskTest.class.getMethod("memoizeString", NativeApi.class, BTuple.class)));
    return nativeMethodLoader;
  }

  private static final java.util.List<String> MEMOIZED = synchronizedList(new ArrayList<>());

  public static BValue memoizeString(NativeApi nativeApi, BTuple args) throws Exception {
    MEMOIZED.add(((BString) args.get(0)).toJavaString());
    return nativeApi.factory().string("result");
  }

  private static void verifyConstTasksOrigin(
      int size, Origin expectedSource, TestReporter reporter) {
    var sources = reporter
        .reports()
        .filter(r -> r.label().equals(VM_EVALUATE.append(":invoke")))
        .map(Report::origin);
    assertThat(sources).containsExactlyElementsIn(resSourceList(size, expectedSource));
  }

  private static java.util.List<Origin> resSourceList(int size, Origin expectedSource) {
    var expected = new ArrayList<>(nCopies(size, expectedSource));
    expected.set(0, EXECUTION);
    return expected;
  }

  private CountingJobContext provideCountingJobContext() {
    return provideCountingJobContext(map());
  }

  private CountingJobContext provideCountingJobContext(Map<Hash, DebugSymbols> debugSymbols) {
    return new CountingJobContext(
        provide().bRefInliner(),
        provide().bytecodeFactory(),
        provide().cachingOperatorEvaluator(),
        provide().scheduler(),
        debugSymbols);
  }

  private static class CountingJobContext extends JobContext {
    private final ConcurrentHashMap<BExpr, AtomicInteger> counters = new ConcurrentHashMap<>();

    private CountingJobContext(
        BRefInliner bRefInliner,
        BytecodeFactory bytecodeFactory,
        CachingOperatorEvaluator cachingOperatorEvaluator,
        Scheduler scheduler,
        Map<Hash, DebugSymbols> debugSymbols) {
      super(
          debugSymbols,
          scheduler,
          cachingOperatorEvaluator,
          bytecodeFactory,
          bRefInliner,
          new VmConfig(128));
    }

    @Override
    public Job newJob(BExpr expr, List<Job> environment, Trace trace) {
      counters.computeIfAbsent(expr, _ -> new AtomicInteger()).incrementAndGet();
      return super.newJob(expr, environment, trace);
    }

    private ConcurrentHashMap<BExpr, AtomicInteger> counters() {
      return counters;
    }
  }

  private static void assertReportsContains(
      List<Report> reports, Level level, String messagePrefix) {
    var contains = reports.stream()
        .anyMatch(r ->
            r.logs().anyMatches(l -> l.level() == level && l.message().startsWith(messagePrefix)));
    assertWithMessage(reports.toString()).that(contains).isTrue();
  }

  private static String detectEnclosingMethodName() {
    StackTraceElement[] stackTrace = Thread.currentThread().getStackTrace();
    if (stackTrace.length > 2) {
      return stackTrace[2].getMethodName();
    } else {
      throw new RuntimeException("Cannot detect enclosing method name.");
    }
  }

  private BEvaluateTask bEvaluate(NativeMethodLoader nativeMethodLoader) {
    var cachingOperatorEvaluator = new CachingOperatorEvaluator(
        provide().computationHashFactory(),
        () -> container(nativeMethodLoader),
        provide().computationCache(),
        provide().scheduler(),
        provide().bytecodeFactory());
    var jobContext = new JobContext(
        map(),
        provide().scheduler(),
        cachingOperatorEvaluator,
        provide().bytecodeFactory(),
        provide().bRefInliner(),
        provide().vmConfig());
    return new BEvaluateTask(jobContext);
  }

  private Container container(NativeMethodLoader nativeMethodLoader) {
    return new Container(
        provide().fileSystem(),
        provide().projectPath(),
        provide().fileContentReader(),
        provide().bytecodeFactory(),
        nativeMethodLoader);
  }
}
