import { useState } from "react";
import { Button, Form, Input, message } from "antd";
import {
  EyeInvisibleOutlined,
  EyeTwoTone,
  ArrowRightOutlined,
  ThunderboltFilled,
} from "@ant-design/icons";
import { Link, useNavigate } from "react-router-dom";

import { login, type LoginParams } from "../api/authApi";
import styles from "./LoginPage.module.css";

/**
 * Login page. On success stores the access token in localStorage and navigates
 * to the workspace; failures surface an error toast without clearing the form.
 */
function LoginPage() {
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);

  const onFinish = async (values: LoginParams) => {
    try {
      setLoading(true);

      const res = await login(values);

      console.log("login response:", res);

      if (res?.accessToken) {
        localStorage.setItem("accessToken", res.accessToken);
      }

      message.success("Login successfully");
      navigate("/workspace");
    } catch (error) {
      console.error("login failed:", error);
      message.error("Login failed. Please check your email and password.");
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className={styles.loginPage}>
      <section className={styles.leftPanel}>
        <div className={styles.logoBox}>
          <div className={styles.logoIcon}>
            <ThunderboltFilled />
          </div>
          <span className={styles.logoText}>LiteTask AI</span>
        </div>

        <div className={styles.leftContent}>
          <h1>
            Lightweight
            <br />
            task management
            <br />
            for agile teams.
          </h1>

          <p>
            Create, assign, and track tasks with built-in AI assistance — all
            hosted locally for maximum privacy.
          </p>

          <div className={styles.tagList}>
            <span>Kanban & List views</span>
            <span>AI Task Assistant</span>
            <span>Team Collaboration</span>
            <span>Activity History</span>
            <span>Local LLM</span>
          </div>
        </div>

        {/* <div className={styles.memberBox}>
          <div className={styles.avatarGroup}>
            <span className={styles.avatarPurple}>AJ</span>
            <span className={styles.avatarGreen}>SM</span>
            <span className={styles.avatarOrange}>RK</span>
            <span className={styles.avatarViolet}>LW</span>
          </div>

          <span className={styles.memberText}>4 team members active</span>
        </div> */}
      </section>

      <section className={styles.rightPanel}>
        <div className={styles.formCard}>
          <h2>Welcome back</h2>
          <p className={styles.subtitle}>
            Sign in to continue to your workspace.
          </p>

          <Form layout="vertical" onFinish={onFinish} requiredMark={false}>
            <Form.Item
              label="EMAIL *"
              name="email"
              rules={[
                { required: true, message: "Please enter your email" },
                { type: "email", message: "Please enter a valid email" },
              ]}
            >
              <Input placeholder="alex@company.com" className={styles.input} />
            </Form.Item>

            <Form.Item
              label="PASSWORD *"
              name="password"
              rules={[
                { required: true, message: "Please enter your password" },
              ]}
            >
              <Input.Password
                placeholder="••••••••"
                className={styles.input}
                iconRender={(visible) =>
                  visible ? <EyeTwoTone /> : <EyeInvisibleOutlined />
                }
              />
            </Form.Item>

            <div className={styles.forgotRow}>
              <Link to="/forgot-password">Forgot password?</Link>
            </div>

            <Button
              type="primary"
              htmlType="submit"
              block
              loading={loading}
              className={styles.signInButton}
            >
              Sign in <ArrowRightOutlined />
            </Button>
          </Form>

          {/* <div className={styles.divider}>
            <span />
            <p>or</p>
            <span />
          </div>

          <Button block className={styles.googleButton}>
            <span className={styles.googleIcon}>G</span>
            Continue with Google
          </Button> */}

          <div className={styles.signupText}>
            Don&apos;t have an account? <Link to="/register">Sign up</Link>
          </div>
        </div>
      </section>
    </div>
  );
}

export default LoginPage;
