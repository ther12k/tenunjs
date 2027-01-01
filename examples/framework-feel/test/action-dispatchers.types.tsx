import {
  defineAction,
  defineScreen,
  type ActionDefinition,
  type ActionDispatchers,
  type ScreenActionContext,
  type SimpleActionHandler,
} from "@tenunjs/core";
import { Button, Column, TextField } from "@tenunjs/widgets";

interface PlanState {
  title: string;
  completed: number;
}

// Compile-time contract exercised by the root typecheck's examples project.
defineScreen({
  name: "ActionDispatchersContract",
  initialState: (): PlanState => ({ title: "", completed: 0 }),
  actions: {
    changePlanTitle({ state, input }: ScreenActionContext<PlanState, string>) {
      state.title = input;
    },
    completeTask({ state }) {
      state.completed++;
    },
    editDraft({ state, input }: ScreenActionContext<PlanState>) {
      if (typeof input === "string") state.title = input;
    },
    restoreTitle({ state, input }: ScreenActionContext<PlanState, string | undefined>) {
      state.title = input ?? "Untitled plan";
    },
    setCompleted: defineAction<PlanState, number>({
      run({ state, input }) { state.completed = input; },
    }),
    resetCompleted: defineAction<PlanState, void>({
      run({ state }) { state.completed = 0; },
    }),
  },
  view({ state, actions }) {
    if (false) {
      actions.changePlanTitle("Release day");
      // @ts-expect-error A required string payload cannot be omitted.
      actions.changePlanTitle();
      // @ts-expect-error A title is not a number.
      actions.changePlanTitle(123);
      // @ts-expect-error Button invokes onPress without a payload.
      <Button onPress={actions.changePlanTitle}>Change title</Button>;

      actions.completeTask();
      actions.editDraft();
      actions.editDraft("Draft");
      actions.restoreTitle();
      actions.restoreTitle("Draft");
      // @ts-expect-error Omission does not allow other payload types.
      actions.restoreTitle(123);
      actions.resetCompleted();
      actions.setCompleted(1);
      // @ts-expect-error A typed ActionDefinition still requires its payload.
      actions.setCompleted();
    }
    return (
      <Column>
        <TextField id="plan-title" value={state.title} onChanged={actions.changePlanTitle} />
        <Button onPress={() => actions.changePlanTitle("New plan")}>Start plan</Button>
        <Button onPress={actions.completeTask}>Complete task</Button>
        <Button onPress={actions.restoreTitle}>Restore title</Button>
        <Button onPress={actions.resetCompleted}>Reset tasks</Button>
      </Column>
    );
  },
});

// Mixed definition|handler unions: every alternative requires a string, so
// omission must stay an error (Dot F-ACTION-DISPATCHER-MIXED-UNION).
type MixedActions = {
  rename: ActionDefinition<PlanState, string> | SimpleActionHandler<PlanState, string>;
  widened: ActionDefinition<PlanState, string> | SimpleActionHandler<PlanState, number>;
};
declare const mixed: ActionDispatchers<MixedActions>;
if (false) {
  mixed.rename("Release day");
  // @ts-expect-error A mixed union still requires its payload.
  mixed.rename();
  // @ts-expect-error Button invokes onPress without a payload.
  const noArg: () => void = mixed.rename;
  void noArg;
  // @ts-expect-error Different required payloads admit no single call.
  mixed.widened("Release day");
  // @ts-expect-error Different required payloads admit no single call.
  mixed.widened(123);
}
