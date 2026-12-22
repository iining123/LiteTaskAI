import { useEffect, useState } from "react";
import { Button, Input, Modal, Skeleton, message } from "antd";
import {
  CheckOutlined,
  CloseOutlined,
  DeleteOutlined,
  EditOutlined,
  PlusOutlined,
  TagsOutlined,
} from "@ant-design/icons";

import {
  createIssueLabel,
  deleteIssueLabel,
  listIssueLabels,
  updateIssueLabel,
  type IssueLabel,
} from "../../api/issueLabelApi";
import type { Project } from "../../api/projectApi";
import styles from "./ProjectLabelManagerModal.module.css";

/**
 * Label-management modal: create, rename, re-colour, and delete issue labels
 * for a project. Labels sort alphabetically and render as colour-tinted pills.
 */

type Props = {
  open: boolean;
  project: Project | null;
  onClose: () => void;
};

const defaultColor = "#635bff";

/** Modal that manages the label list for a single project. */
function ProjectLabelManagerModal({ open, project, onClose }: Props) {
  const [labels, setLabels] = useState<IssueLabel[]>([]);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [newName, setNewName] = useState("");
  const [newColor, setNewColor] = useState(defaultColor);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingName, setEditingName] = useState("");
  const [editingColor, setEditingColor] = useState(defaultColor);

  useEffect(() => {
    if (!open || !project) return;

    let cancelled = false;
    listIssueLabels(project.id)
      .then((items) => {
        if (!cancelled) {
          setLabels(items);
          setLoading(false);
        }
      })
      .catch((error) => {
        console.error(error);
        if (!cancelled) {
          setLoading(false);
          message.error(
            error instanceof Error ? error.message : "Failed to load labels."
          );
        }
      });

    return () => {
      cancelled = true;
    };
  }, [open, project]);

  const handleCreate = async () => {
    const name = newName.trim();
    if (!project || !name) {
      message.warning("Enter a label name.");
      return;
    }

    try {
      setSaving(true);
      const created = await createIssueLabel(project.id, {
        name,
        color: newColor,
      });
      setLabels((current) =>
        [...current, created].sort((a, b) => a.name.localeCompare(b.name))
      );
      setNewName("");
      setNewColor(defaultColor);
      message.success("Label created.");
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to create label."
      );
    } finally {
      setSaving(false);
    }
  };

  const startEditing = (label: IssueLabel) => {
    setEditingId(label.id);
    setEditingName(label.name);
    setEditingColor(label.color || defaultColor);
  };

  const saveEditing = async () => {
    const name = editingName.trim();
    if (!editingId || !name) {
      message.warning("Label name cannot be empty.");
      return;
    }

    try {
      setSaving(true);
      const updated = await updateIssueLabel(editingId, {
        name,
        color: editingColor,
      });
      setLabels((current) =>
        current
          .map((label) => (label.id === updated.id ? updated : label))
          .sort((a, b) => a.name.localeCompare(b.name))
      );
      setEditingId(null);
      message.success("Label updated.");
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to update label."
      );
    } finally {
      setSaving(false);
    }
  };

  const confirmDelete = (label: IssueLabel) => {
    Modal.confirm({
      title: "Delete this label?",
      content: `The label “${label.name}” will be removed from every task.`,
      okText: "Delete",
      okType: "danger",
      cancelText: "Cancel",
      onOk: async () => {
        await deleteIssueLabel(label.id);
        setLabels((current) =>
          current.filter((item) => item.id !== label.id)
        );
        if (editingId === label.id) setEditingId(null);
        message.success("Label deleted.");
      },
    });
  };

  return (
    <Modal
      centered
      className={styles.modal}
      footer={null}
      onCancel={onClose}
      open={open}
      title={
        <div className={styles.title}>
          <span><TagsOutlined /></span>
          <div>
            <strong>Label management</strong>
            <small>{project?.name ?? "Project"}</small>
          </div>
        </div>
      }
      width={580}
    >
      <div className={styles.createRow}>
        <input
          aria-label="Label color"
          className={styles.colorInput}
          onChange={(event) => setNewColor(event.target.value)}
          type="color"
          value={newColor}
        />
        <Input
          onChange={(event) => setNewName(event.target.value)}
          onPressEnter={() => void handleCreate()}
          placeholder="New label name"
          value={newName}
        />
        <Button
          icon={<PlusOutlined />}
          loading={saving}
          onClick={() => void handleCreate()}
          type="primary"
        >
          Add
        </Button>
      </div>

      <div className={styles.labelList}>
        {loading ? (
          <Skeleton active paragraph={{ rows: 4 }} />
        ) : labels.length === 0 ? (
          <div className={styles.empty}>No labels yet. Create the first one above.</div>
        ) : (
          labels.map((label) => (
            <div className={styles.labelRow} key={label.id}>
              {editingId === label.id ? (
                <>
                  <input
                    aria-label="Edit label color"
                    className={styles.colorInput}
                    onChange={(event) => setEditingColor(event.target.value)}
                    type="color"
                    value={editingColor}
                  />
                  <Input
                    onChange={(event) => setEditingName(event.target.value)}
                    onPressEnter={() => void saveEditing()}
                    value={editingName}
                  />
                  <Button
                    aria-label="Save label"
                    icon={<CheckOutlined />}
                    loading={saving}
                    onClick={() => void saveEditing()}
                    type="text"
                  />
                  <Button
                    aria-label="Cancel editing"
                    icon={<CloseOutlined />}
                    onClick={() => setEditingId(null)}
                    type="text"
                  />
                </>
              ) : (
                <>
                  <span
                    className={styles.labelPreview}
                    style={{
                      backgroundColor: `${label.color || defaultColor}1f`,
                      color: label.color || defaultColor,
                    }}
                  >
                    <i style={{ backgroundColor: label.color || defaultColor }} />
                    {label.name}
                  </span>
                  <span className={styles.spacer} />
                  <Button
                    aria-label={`Edit ${label.name}`}
                    icon={<EditOutlined />}
                    onClick={() => startEditing(label)}
                    type="text"
                  />
                  <Button
                    aria-label={`Delete ${label.name}`}
                    className={styles.deleteButton}
                    icon={<DeleteOutlined />}
                    onClick={() => confirmDelete(label)}
                    type="text"
                  />
                </>
              )}
            </div>
          ))
        )}
      </div>
    </Modal>
  );
}

export default ProjectLabelManagerModal;
