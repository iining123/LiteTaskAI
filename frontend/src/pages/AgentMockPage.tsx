import { useEffect, useState } from "react";
import { Button, ConfigProvider, Segmented, Tag, Tooltip, theme } from "antd";
import { PauseOutlined, PlayCircleOutlined, ReloadOutlined, RobotOutlined } from "@ant-design/icons";
import AiResult from "../features/agent-system/components/AiResult";
import { createMockPreview, type MockPhase, type MockScenario } from "../features/agent-system/mockPreview";
import styles from "./AgentMockPage.module.css";

/** Development-only visual fixture; real cards consume the simulated event sequence. */
export default function AgentMockPage() {
  const [phase, setPhase] = useState<MockPhase>("reading");
  const [scenario, setScenario] = useState<MockScenario>("success");
  const [playing, setPlaying] = useState(false);
  const view = createMockPreview(phase, scenario);

  useEffect(() => {
    if (!playing || phase === "completed") return;
    // Separate stages long enough to inspect; cancel on pause, manual selection or unmount.
    const timer = window.setTimeout(() => {
      if (phase === "reading") setPhase("analyzing");
      else {
        setPhase("completed");
        setPlaying(false);
      }
    }, 3000);
    return () => window.clearTimeout(timer);
  }, [phase, playing]);

  function selectPhase(value: MockPhase) {
    setPlaying(false);
    setPhase(value);
  }

  function selectScenario(value: MockScenario) {
    setPlaying(false);
    setPhase("reading");
    setScenario(value);
  }

  function togglePlayback() {
    if (phase === "completed") setPhase("reading");
    setPlaying((current) => !current);
  }

  return <ConfigProvider theme={{ algorithm: theme.defaultAlgorithm,
    token: { colorPrimary: "#2563eb", borderRadius: 8 } }}>
    <main className={styles.page}>
      <div className={styles.content}>
        <header className={styles.header}>
          <h1><RobotOutlined /> AI Assistant</h1>
          <Tag color="gold">Mock</Tag>
        </header>
        <div className={styles.toolbar}>
          <div className={styles.control}>
            <span id="mock-scenario-label">Scenario</span>
            <Segmented aria-labelledby="mock-scenario-label" value={scenario} onChange={selectScenario}
              options={[{ label: "Success", value: "success" }, { label: "Tool failure", value: "tool-failure" },
                { label: "Agent failure", value: "agent-failure" }]} />
          </div>
          <div className={styles.control}>
            <span id="mock-phase-label">Phase</span>
            <Segmented aria-labelledby="mock-phase-label" value={phase} onChange={selectPhase}
              options={[{ label: "Reading", value: "reading" }, { label: "Analyzing", value: "analyzing" },
                { label: "Finished", value: "completed" }]} />
          </div>
          <div className={styles.playback}>
            <Tooltip title={playing ? "Pause" : "Play"}>
              <Button aria-label={playing ? "Pause" : "Play"} icon={playing ? <PauseOutlined /> : <PlayCircleOutlined />}
                onClick={togglePlayback} />
            </Tooltip>
            <Tooltip title="Reset">
              <Button aria-label="Reset" icon={<ReloadOutlined />} onClick={() => selectPhase("reading")} />
            </Tooltip>
          </div>
        </div>
        <AiResult view={view} pending={phase !== "completed"} />
      </div>
    </main>
  </ConfigProvider>;
}
