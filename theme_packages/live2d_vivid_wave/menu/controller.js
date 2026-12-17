/* Pure Live2D motion state machine (standard + custom DLL trigger chains). */
(function (global) {
  "use strict";

  const TIME_EPSILON = 1e-4;

  class Live2DController {
    constructor(profile) {
      this.profile = profile;
      this.current = null;
      this.elapsed = 0;
      this.active = false;
      this.pendingSteps = [];
    }

    get currentGroup() {
      return this.current ? this.current.group : null;
    }

    onEvent(event) {
      switch (event.type) {
        case "enterMenu":
          this.active = true;
          return this.play("In") || this.play("Idle");
        case "confirmMenu":
          if (!this.active) return null;
          return this.play("Ok") || this.play("Idle");
        case "exitMenu":
          if (!this.active) return null;
          this.active = false;
          return this.play("Out");
        case "enterResult":
          this.active = true;
          return this.play(event.rankGroup) || this.play("Idle");
        case "screenGone":
          return this.reset();
        default:
          return null;
      }
    }

    onTick(deltaSeconds) {
      const spec = this.current;
      if (!spec || spec.loop) return null;
      this.elapsed += deltaSeconds;
      if (this.elapsed + TIME_EPSILON < spec.duration) return null;
      if (this.pendingSteps.length > 0) {
        return this.playStep(this.pendingSteps.shift());
      }
      if (!spec.nextGroup) {
        this.current = null;
        return null;
      }
      return this.play(spec.nextGroup);
    }

    trigger(target) {
      const key = target && typeof target === "object" ? target.param1 : target;
      const trigger = this.profile.triggers.find(
        (item) => item.param1 === key || item.name === key || String(item.param1) === String(key)
      );
      if (!trigger || trigger.steps.length === 0) return null;
      this.active = true;
      this.pendingSteps = trigger.steps.slice(1);
      const cmd = this.playStep(trigger.steps[0]);
      if (cmd) {
        cmd.trigger = trigger.name;
        cmd.reset = trigger.reset;
      }
      return cmd;
    }

    playGroup(group) {
      this.active = true;
      return this.play(group);
    }

    play(group) {
      const spec = this.profile.motions.get(group);
      if (!spec) return null;
      this.pendingSteps = [];
      this.current = spec;
      this.elapsed = 0;
      return {
        group: spec.group,
        loop: spec.loop,
        fadeIn: spec.fadeIn,
        fadeOut: spec.fadeOut,
        trigger: null,
        reset: false,
      };
    }

    playStep(step) {
      const spec = this.profile.motions.get(step.group);
      if (!spec) return null;
      this.current = { ...spec, loop: step.loop, nextGroup: null };
      this.elapsed = 0;
      return {
        group: spec.group,
        loop: step.loop,
        fadeIn: spec.fadeIn,
        fadeOut: spec.fadeOut,
        trigger: null,
        reset: false,
      };
    }

    reset() {
      this.active = false;
      this.current = null;
      this.elapsed = 0;
      this.pendingSteps = [];
      return null;
    }
  }

  global.Live2DController = Live2DController;
})(window);
